package io.outageexplorer.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.outageexplorer.connector.ParquetStore;
import io.outageexplorer.connector.Route;
import java.io.IOException;
import java.io.InputStream;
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
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rebuilds the analytical model from the raw Parquet.
 *
 * <p>Each dataset is one SELECT in {@code src/main/resources/model/<name>.sql}, so the
 * transformation logic is readable and re-runnable SQL rather than Java. Datasets are built in
 * the order listed, inside one in-memory DuckDB session, and each may read the ones before it.
 *
 * <p>The model is derived data: it is rebuilt in full every time (about a second for the whole
 * history) instead of being updated incrementally, which removes a class of "model out of step
 * with raw" bugs. Every dataset is written to a temporary file first; the stored files are only
 * replaced after all of them were built, so a failing query leaves the previous model in place.
 */
public class ModelBuilder {

    /** Build order matters: later datasets read earlier ones. */
    public static final List<String> DATASETS = List.of(
            "fact_generator_outage",
            "fact_facility_outage",
            "fact_national_outage",
            "dim_facility",
            "dim_generator",
            "metric_fleet_offline_daily",
            "dq_reconciliation_daily",
            "dq_issues");

    public record ModelReport(Instant builtAt, Map<String, Long> rows, Map<String, Long> issuesByCheck) {}

    private static final Logger log = LoggerFactory.getLogger(ModelBuilder.class);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).enable(SerializationFeature.INDENT_OUTPUT);

    private final Path dataDir;
    private final Clock clock;

    public ModelBuilder(Path dataDir) {
        this(dataDir, Clock.systemUTC());
    }

    ModelBuilder(Path dataDir, Clock clock) {
        this.dataDir = dataDir;
        this.clock = clock;
    }

    public Path fileFor(String dataset) {
        return dataDir.resolve("model").resolve(dataset + ".parquet");
    }

    public ModelReport build() {
        ParquetStore store = new ParquetStore(dataDir);
        for (Route route : Route.values()) {
            if (store.partitions(route).isEmpty()) {
                throw new ModelException("No raw data for the " + route.datasetName()
                        + " route; run the connector first", null);
            }
        }
        Path modelDir = dataDir.resolve("model");
        Map<String, Long> rows = new LinkedHashMap<>();
        Map<String, Long> issues = new TreeMap<>();
        Map<String, Path> built = new LinkedHashMap<>();
        try {
            Files.createDirectories(modelDir);
            try (Connection db = DriverManager.getConnection("jdbc:duckdb:"); Statement st = db.createStatement()) {
                for (Route route : Route.values()) {
                    // The path-derived year column is a storage detail; the model reads business columns only.
                    st.execute("CREATE VIEW raw_" + route.datasetName() + " AS SELECT * EXCLUDE (year) FROM "
                            + store.scanSql(route));
                }
                for (String dataset : DATASETS) {
                    st.execute("CREATE TABLE " + dataset + " AS " + sql(dataset));
                    Path tmp = Files.createTempFile(modelDir, dataset + "-", ".parquet.tmp");
                    built.put(dataset, tmp);
                    st.execute("COPY " + dataset + " TO '" + tmp.toAbsolutePath().toString().replace('\\', '/')
                            .replace("'", "''") + "' (FORMAT parquet, COMPRESSION zstd)");
                    rows.put(dataset, scalar(st, "SELECT count(*) FROM " + dataset));
                }
                try (ResultSet rs = st.executeQuery("SELECT check_id, count(*) FROM dq_issues GROUP BY check_id")) {
                    while (rs.next()) {
                        issues.put(rs.getString(1), rs.getLong(2));
                    }
                }
            }
            // Everything built: only now replace what is stored.
            for (Map.Entry<String, Path> entry : built.entrySet()) {
                move(entry.getValue(), fileFor(entry.getKey()));
            }
            ModelReport report = new ModelReport(clock.instant(), rows, issues);
            Files.writeString(modelDir.resolve("_manifest.json"), JSON.writeValueAsString(report),
                    StandardCharsets.UTF_8);
            log.info("Model built: {} rows, issues {}", rows, issues);
            return report;
        } catch (SQLException | IOException e) {
            throw new ModelException("Model build failed, previous model left in place: " + e.getMessage(), e);
        } finally {
            for (Path tmp : built.values()) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // a leftover temp file is harmless and is not a reason to hide the real error
                }
            }
        }
    }

    /** The SELECT that defines a dataset, as shipped in the jar. */
    public static String sql(String dataset) {
        try (InputStream in = ModelBuilder.class.getResourceAsStream("/model/" + dataset + ".sql")) {
            if (in == null) {
                throw new IllegalArgumentException("No model SQL for dataset " + dataset);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void move(Path tmp, Path target) throws IOException {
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

    public static class ModelException extends RuntimeException {
        public ModelException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
