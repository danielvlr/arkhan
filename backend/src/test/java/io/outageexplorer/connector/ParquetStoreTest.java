package io.outageexplorer.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.outageexplorer.connector.ParquetStore.MergeResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParquetStoreTest {

    private static final Instant T1 = Instant.parse("2024-02-01T10:00:00Z");
    private static final Instant T2 = Instant.parse("2024-02-02T10:00:00Z");

    @TempDir
    Path dataDir;

    private ParquetStore store;

    @BeforeEach
    void setUp() {
        store = new ParquetStore(dataDir);
    }

    private static OutageRow gen(String day, String facility, String generator, double capacity, double outage) {
        return new OutageRow(LocalDate.parse(day), facility, "Plant " + facility, generator, capacity, outage,
                capacity == 0 ? null : outage / capacity * 100);
    }

    /** Runs a query where $FILE is every partition of the route, read the way the backend will. */
    private List<List<Object>> read(Route route, String sql) throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = db.createStatement();
                ResultSet rs = st.executeQuery(sql.replace("$FILE", store.scanSql(route)))) {
            List<List<Object>> out = new ArrayList<>();
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= n; i++) {
                    row.add(rs.getObject(i));
                }
                out.add(row);
            }
            return out;
        }
    }

    @Test
    void firstLoadWritesTypedParquet() throws Exception {
        MergeResult result = store.merge(Route.GENERATOR,
                List.of(gen("2024-01-02", "46", "2", 1200, 0), gen("2024-01-01", "46", "1", 1100, 550)), "run1", T1);

        assertThat(result).isEqualTo(new MergeResult(0, 2, 0, 2));
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = db.createStatement();
                ResultSet rs = st.executeQuery("SELECT * FROM read_parquet('"
                        + store.partitionFile(Route.GENERATOR, 2024).toString().replace('\\', '/')
                        + "', hive_partitioning = false) ORDER BY period")) {
            ResultSetMetaData meta = rs.getMetaData();
            List<String> schema = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                schema.add(meta.getColumnName(i) + ":" + meta.getColumnTypeName(i));
            }
            assertThat(schema).containsExactly("period:DATE", "facility_id:VARCHAR", "facility_name:VARCHAR",
                    "generator_id:VARCHAR", "capacity_mw:DOUBLE", "outage_mw:DOUBLE", "percent_outage:DOUBLE",
                    "_ingested_at:TIMESTAMP", "_run_id:VARCHAR");
            rs.next();
            assertThat(rs.getObject("period", LocalDate.class)).isEqualTo(LocalDate.parse("2024-01-01"));
            assertThat(rs.getDouble("percent_outage")).isEqualTo(50.0);
        }
    }

    @Test
    void loadingTheSameRowsTwiceChangesNothing() throws Exception {
        List<OutageRow> rows = List.of(gen("2024-01-01", "46", "1", 1100, 550), gen("2024-01-01", "46", "2", 1200, 0));
        store.merge(Route.GENERATOR, rows, "run1", T1);
        byte[] bytesAfterFirst = Files.readAllBytes(store.partitionFile(Route.GENERATOR, 2024));

        MergeResult second = store.merge(Route.GENERATOR, rows, "run2", T2);

        assertThat(second).isEqualTo(new MergeResult(2, 0, 0, 2));
        assertThat(Files.readAllBytes(store.partitionFile(Route.GENERATOR, 2024))).isEqualTo(bytesAfterFirst);
        assertThat(read(Route.GENERATOR, "SELECT DISTINCT _run_id FROM $FILE")).containsExactly(List.of("run1"));
    }

    @Test
    void changedValuesReplaceTheStoredRowAndNewKeysAreAppended() throws Exception {
        store.merge(Route.GENERATOR,
                List.of(gen("2024-01-01", "46", "1", 1100, 550), gen("2024-01-01", "46", "2", 1200, 0)), "run1", T1);

        MergeResult result = store.merge(Route.GENERATOR,
                List.of(gen("2024-01-01", "46", "1", 1100, 1100), // revised by EIA
                        gen("2024-01-01", "46", "2", 1200, 0), // unchanged
                        gen("2024-01-02", "46", "1", 1100, 0)), // new day
                "run2", T2);

        assertThat(result).isEqualTo(new MergeResult(2, 1, 1, 3));
        assertThat(read(Route.GENERATOR,
                "SELECT period::VARCHAR, generator_id, outage_mw, _run_id FROM $FILE ORDER BY period, generator_id"))
                .containsExactly(
                        List.of("2024-01-01", "1", 1100.0, "run2"),
                        List.of("2024-01-01", "2", 0.0, "run1"),
                        List.of("2024-01-02", "1", 0.0, "run2"));
    }

    @Test
    void sameGeneratorIdInTwoFacilitiesAreDifferentRows() {
        MergeResult result = store.merge(Route.GENERATOR,
                List.of(gen("2024-01-01", "46", "1", 1100, 0), gen("2024-01-01", "204", "1", 1065, 0)), "run1", T1);

        assertThat(result.rowsAfter()).isEqualTo(2);
        assertThat(store.count(Route.GENERATOR)).isEqualTo(2);
    }

    @Test
    void nationalGrainIsKeyedByPeriodOnly() throws Exception {
        store.merge(Route.NATIONAL, List.of(new OutageRow(LocalDate.parse("2024-01-01"), null, null, null, 95000,
                4000, 4.21)), "run1", T1);
        MergeResult result = store.merge(Route.NATIONAL, List.of(new OutageRow(LocalDate.parse("2024-01-01"), null,
                null, null, 95000, 4100, null)), "run2", T2);

        assertThat(result).isEqualTo(new MergeResult(1, 0, 1, 1));
        assertThat(read(Route.NATIONAL, "SELECT outage_mw, percent_outage FROM $FILE"))
                .containsExactly(java.util.Arrays.asList(4100.0, null));
        assertThat(store.maxPeriod(Route.NATIONAL)).isEqualTo(LocalDate.parse("2024-01-01"));
    }

    @Test
    void batchWithRepeatedKeyIsRefusedInsteadOfStoringDuplicates() {
        assertThatThrownBy(() -> store.merge(Route.GENERATOR,
                List.of(gen("2024-01-01", "46", "1", 1100, 0), gen("2024-01-01", "46", "1", 1100, 500)), "run1", T1))
                .isInstanceOf(ParquetStore.StoreException.class)
                .hasMessageContaining("more than once");
        assertThat(Files.exists(store.partitionFile(Route.GENERATOR, 2024))).isFalse();
    }

    @Test
    void emptyBatchIsANoOp() {
        assertThat(store.merge(Route.FACILITY, List.of(), "run1", T1)).isEqualTo(new MergeResult(0, 0, 0, 0));
        assertThat(Files.exists(store.directoryFor(Route.FACILITY))).isFalse();
        assertThat(store.maxPeriod(Route.FACILITY)).isNull();
    }

    @Test
    void failedMergeLeavesStoredFileUntouchedAndNoTempFilesBehind() throws Exception {
        store.merge(Route.FACILITY, List.of(new OutageRow(LocalDate.parse("2024-01-01"), "46", "Browns Ferry", null,
                3600, 0, 0.0)), "run1", T1);
        Path file = store.partitionFile(Route.FACILITY, 2024);
        // Corrupt what the next merge has to read: it must fail before any swap happens.
        byte[] good = Files.readAllBytes(file);
        Files.write(file, new byte[] {1, 2, 3});

        assertThatThrownBy(() -> store.merge(Route.FACILITY, List.of(new OutageRow(LocalDate.parse("2024-01-02"),
                "46", "Browns Ferry", null, 3600, 0, 0.0)), "run2", T2))
                .isInstanceOf(ParquetStore.StoreException.class);

        assertThat(Files.readAllBytes(file)).containsExactly(1, 2, 3);
        try (var files = Files.list(file.getParent())) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("data.parquet");
        }
        Files.write(file, good);
        assertThat(store.count(Route.FACILITY)).isEqualTo(1);
    }

    @Test
    void rowsAreSplitIntoOnePartitionPerYear() throws Exception {
        MergeResult result = store.merge(Route.GENERATOR,
                List.of(gen("2023-12-31", "46", "1", 1100, 0), gen("2024-01-01", "46", "1", 1100, 550),
                        gen("2024-01-02", "46", "1", 1100, 0)), "run1", T1);

        assertThat(result).isEqualTo(new MergeResult(0, 3, 0, 3));
        assertThat(store.partitions(Route.GENERATOR)).containsExactly(2023, 2024);
        assertThat(store.count(Route.GENERATOR)).isEqualTo(3);
        assertThat(store.maxPeriod(Route.GENERATOR)).isEqualTo(LocalDate.parse("2024-01-02"));
        // the directory name surfaces as a column, which is what partition pruning filters on
        assertThat(read(Route.GENERATOR, "SELECT year, count(*) FROM $FILE GROUP BY year ORDER BY year"))
                .containsExactly(List.of(2023L, 1L), List.of(2024L, 2L));
    }

    @Test
    void mergingIntoOneYearDoesNotRewriteTheOthers() throws Exception {
        store.merge(Route.GENERATOR,
                List.of(gen("2023-12-31", "46", "1", 1100, 0), gen("2024-01-01", "46", "1", 1100, 550)), "run1", T1);
        Path older = store.partitionFile(Route.GENERATOR, 2023);
        byte[] olderBytes = Files.readAllBytes(older);
        var olderModified = Files.getLastModifiedTime(older);

        MergeResult result = store.merge(Route.GENERATOR, List.of(gen("2024-01-02", "46", "1", 1100, 0)), "run2", T2);

        assertThat(result).isEqualTo(new MergeResult(1, 1, 0, 2)); // counts cover the 2024 partition only
        assertThat(store.count(Route.GENERATOR)).isEqualTo(3);
        assertThat(Files.readAllBytes(older)).isEqualTo(olderBytes);
        assertThat(Files.getLastModifiedTime(older)).isEqualTo(olderModified);
        assertThat(read(Route.GENERATOR, "SELECT DISTINCT _run_id FROM $FILE WHERE year = 2023"))
                .containsExactly(List.of("run1"));
    }

    @Test
    void partitionFilesDoNotCarryTheYearColumn() throws Exception {
        store.merge(Route.NATIONAL, List.of(new OutageRow(LocalDate.parse("2024-01-01"), null, null, null, 95000,
                4000, 4.21)), "run1", T1);
        // a second merge reads the file back; if the path-derived column leaked in, it would be written here
        store.merge(Route.NATIONAL, List.of(new OutageRow(LocalDate.parse("2024-01-02"), null, null, null, 95000,
                0, 0.0)), "run2", T2);

        try (Connection db = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = db.createStatement();
                ResultSet rs = st.executeQuery("DESCRIBE SELECT * FROM read_parquet('"
                        + store.partitionFile(Route.NATIONAL, 2024).toString().replace('\\', '/')
                        + "', hive_partitioning = false)")) {
            List<String> names = new ArrayList<>();
            while (rs.next()) {
                names.add(rs.getString(1));
            }
            assertThat(names).containsExactly("period", "capacity_mw", "outage_mw", "percent_outage", "_ingested_at",
                    "_run_id");
        }
    }
}
