package io.outageexplorer.connector;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Stores each route as one Parquet file ({@code <dataDir>/raw/<dataset>/data.parquet}) and
 * merges new extracts into it by natural key.
 *
 * <p>Re-run safety comes from two things:
 * <ul>
 *   <li>the merge is an upsert on the natural key, so loading the same rows twice changes nothing;</li>
 *   <li>the new file is written next to the old one and swapped in with an atomic rename, so a
 *       crash mid-write leaves the previous file intact instead of a half-written one.</li>
 * </ul>
 * Rows are never deleted: if EIA drops a row we keep the last value we saw.
 */
public class ParquetStore {

    public record MergeResult(long rowsBefore, long inserted, long updated, long rowsAfter) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    private final Path dataDir;

    public ParquetStore(Path dataDir) {
        this.dataDir = dataDir;
    }

    public Path fileFor(Route route) {
        return dataDir.resolve("raw").resolve(route.datasetName()).resolve("data.parquet");
    }

    /** Typed business columns of a route, in file order. */
    static List<String[]> columns(Route route) {
        List<String[]> cols = new ArrayList<>();
        cols.add(new String[] {"period", "DATE"});
        if (route.hasFacility()) {
            cols.add(new String[] {"facility_id", "VARCHAR"});
            cols.add(new String[] {"facility_name", "VARCHAR"});
        }
        if (route.hasGenerator()) {
            cols.add(new String[] {"generator_id", "VARCHAR"});
        }
        cols.add(new String[] {"capacity_mw", "DOUBLE"});
        cols.add(new String[] {"outage_mw", "DOUBLE"});
        cols.add(new String[] {"percent_outage", "DOUBLE"});
        return cols;
    }

    public long count(Route route) {
        Path file = fileFor(route);
        if (!Files.exists(file)) {
            return 0;
        }
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = db.createStatement()) {
            return scalar(st, "SELECT count(*) FROM read_parquet(" + lit(file) + ")");
        } catch (SQLException e) {
            throw new StoreException("Cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    /** Latest period stored for a route, or null when nothing is stored yet. */
    public LocalDate maxPeriod(Route route) {
        Path file = fileFor(route);
        if (!Files.exists(file)) {
            return null;
        }
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = db.createStatement();
                ResultSet rs = st.executeQuery("SELECT max(period) FROM read_parquet(" + lit(file) + ")")) {
            rs.next();
            java.sql.Date max = rs.getDate(1);
            return max == null ? null : max.toLocalDate();
        } catch (SQLException e) {
            throw new StoreException("Cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    public MergeResult merge(Route route, List<OutageRow> rows, String runId, Instant ingestedAt) {
        Path target = fileFor(route);
        if (rows.isEmpty()) {
            long existing = count(route);
            return new MergeResult(existing, 0, 0, existing);
        }
        Path staging = null;
        Path tmp = target.resolveSibling("data.parquet." + runId + ".tmp");
        try {
            Files.createDirectories(target.getParent());
            staging = Files.createTempFile(target.getParent(), "staging-", ".ndjson");
            writeStaging(route, rows, staging);

            MergeResult result;
            try (Connection db = DriverManager.getConnection("jdbc:duckdb:");
                    Statement st = db.createStatement()) {
                result = mergeInto(st, route, staging, target, tmp, runId, ingestedAt);
            }
            if (result.inserted() == 0 && result.updated() == 0) {
                // Nothing changed: leave the stored file byte-for-byte as it was.
                Files.deleteIfExists(tmp);
                return result;
            }
            swap(tmp, target);
            return result;
        } catch (SQLException | IOException e) {
            throw new StoreException("Merge into " + target + " failed, stored file left untouched: "
                    + e.getMessage(), e);
        } finally {
            deleteQuietly(staging);
            deleteQuietly(tmp);
        }
    }

    private MergeResult mergeInto(Statement st, Route route, Path staging, Path target, Path tmp, String runId,
            Instant ingestedAt) throws SQLException {
        List<String[]> cols = columns(route);
        String colSpec = cols.stream().map(c -> c[0] + ": '" + c[1] + "'").collect(Collectors.joining(", "));
        String colList = cols.stream().map(c -> c[0]).collect(Collectors.joining(", "));
        List<String> keys = route.keyColumns();
        String keyEq = keys.stream().map(k -> "i." + k + " = e." + k).collect(Collectors.joining(" AND "));
        String changed = cols.stream().map(c -> c[0]).filter(c -> !keys.contains(c))
                .map(c -> "i." + c + " IS DISTINCT FROM e." + c).collect(Collectors.joining(" OR "));

        st.execute("CREATE TEMP TABLE incoming AS SELECT " + colList + ", TIMESTAMP '" + TS.format(ingestedAt)
                + "' AS _ingested_at, " + lit(runId) + " AS _run_id FROM read_json(" + lit(staging)
                + ", format = 'newline_delimited', columns = {" + colSpec + "})");
        // The upsert below assumes one incoming row per key; two would both be written.
        long duplicateKeys = scalar(st, "SELECT count(*) FROM (SELECT 1 FROM incoming GROUP BY "
                + String.join(", ", keys) + " HAVING count(*) > 1)");
        if (duplicateKeys > 0) {
            throw new SQLException(duplicateKeys + " natural keys appear more than once in the batch; "
                    + "the caller must deduplicate first");
        }
        if (Files.exists(target)) {
            st.execute("CREATE TEMP TABLE existing AS SELECT * FROM read_parquet(" + lit(target) + ")");
        } else {
            st.execute("CREATE TEMP TABLE existing AS SELECT * FROM incoming LIMIT 0");
        }
        // delta = incoming rows that are new, or whose values differ from what is stored.
        // Unchanged rows keep their original _ingested_at / _run_id, which is what makes
        // "when did we first see this value" answerable later.
        st.execute("CREATE TEMP TABLE delta AS SELECT i.*, (e.period IS NULL) AS _is_new FROM incoming i "
                + "LEFT JOIN existing e ON " + keyEq + " WHERE e.period IS NULL OR " + changed);

        long before = scalar(st, "SELECT count(*) FROM existing");
        long inserted = scalar(st, "SELECT count(*) FROM delta WHERE _is_new");
        long updated = scalar(st, "SELECT count(*) FROM delta WHERE NOT _is_new");
        if (inserted + updated > 0) {
            String deltaKeyEq = keyEq.replace("i.", "d.");
            st.execute("COPY (SELECT * FROM (SELECT * FROM existing e WHERE NOT EXISTS (SELECT 1 FROM delta d WHERE "
                    + deltaKeyEq + ") UNION ALL BY NAME SELECT * EXCLUDE (_is_new) FROM delta) ORDER BY "
                    + String.join(", ", keys) + ") TO " + lit(tmp) + " (FORMAT parquet, COMPRESSION zstd)");
        }
        return new MergeResult(before, inserted, updated, before + inserted);
    }

    private static void writeStaging(Route route, List<OutageRow> rows, Path staging) throws IOException {
        try (BufferedWriter out = Files.newBufferedWriter(staging, StandardCharsets.UTF_8)) {
            for (OutageRow row : rows) {
                ObjectNode node = JSON.createObjectNode();
                node.put("period", row.period().toString());
                if (route.hasFacility()) {
                    node.put("facility_id", row.facilityId());
                    node.put("facility_name", row.facilityName());
                }
                if (route.hasGenerator()) {
                    node.put("generator_id", row.generatorId());
                }
                node.put("capacity_mw", row.capacityMw());
                node.put("outage_mw", row.outageMw());
                node.put("percent_outage", row.percentOutage());
                out.write(JSON.writeValueAsString(node));
                out.newLine();
            }
        }
    }

    private static void swap(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static long scalar(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** SQL string literal for a path or value. Forward slashes keep Windows paths valid. */
    private static String lit(Object value) {
        String text = value instanceof Path p ? p.toAbsolutePath().toString().replace('\\', '/') : value.toString();
        return "'" + text.replace("'", "''") + "'";
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static class StoreException extends RuntimeException {
        public StoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
