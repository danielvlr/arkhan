package io.outageexplorer.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.outageexplorer.connector.OutageRow;
import io.outageexplorer.connector.ParquetStore;
import io.outageexplorer.connector.Route;
import io.outageexplorer.model.ModelBuilder.ModelReport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Builds the model from small hand-made raw data. Each test plants one condition the real data
 * showed (or that the model must survive) and checks how the model reports it.
 */
class ModelBuilderTest {

    @TempDir
    Path dataDir;

    private ParquetStore store;
    private ModelBuilder builder;
    private final List<OutageRow> national = new ArrayList<>();
    private final List<OutageRow> facility = new ArrayList<>();
    private final List<OutageRow> generator = new ArrayList<>();

    @BeforeEach
    void setUp() {
        store = new ParquetStore(dataDir);
        builder = new ModelBuilder(dataDir);
    }

    /** Adds one generator-day. Facility and national rows are derived by {@link #storeConsistent()}. */
    private void gen(String day, String facilityId, String generatorId, double capacity, double outage) {
        generator.add(new OutageRow(LocalDate.parse(day), facilityId, "Plant " + facilityId, generatorId, capacity,
                outage, capacity == 0 ? 0.0 : Math.round(10000 * outage / capacity) / 100.0));
    }

    /** Derives facility and national rows as exact sums of the generators, the way EIA does, then stores all. */
    private void storeConsistent() {
        generator.stream().map(OutageRow::period).distinct().forEach(day -> {
            List<OutageRow> rows = generator.stream().filter(r -> r.period().equals(day)).toList();
            rows.stream().map(OutageRow::facilityId).distinct().forEach(id -> {
                List<OutageRow> units = rows.stream().filter(r -> r.facilityId().equals(id)).toList();
                facility.add(sum(day, id, units));
            });
            national.add(sum(day, null, rows));
        });
        storeAll();
    }

    private static OutageRow sum(LocalDate day, String facilityId, List<OutageRow> rows) {
        double capacity = rows.stream().mapToDouble(OutageRow::capacityMw).sum();
        double outage = rows.stream().mapToDouble(OutageRow::outageMw).sum();
        return new OutageRow(day, facilityId, facilityId == null ? null : "Plant " + facilityId, null, capacity,
                outage, capacity == 0 ? 0.0 : Math.round(10000 * outage / capacity) / 100.0);
    }

    private void storeAll() {
        Instant now = Instant.parse("2024-06-01T00:00:00Z");
        store.merge(Route.NATIONAL, national, "run1", now);
        store.merge(Route.FACILITY, facility, "run1", now);
        store.merge(Route.GENERATOR, generator, "run1", now);
    }

    private List<List<Object>> query(String sql) throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:"); Statement st = db.createStatement()) {
            for (String dataset : ModelBuilder.DATASETS) {
                st.execute("CREATE VIEW " + dataset + " AS SELECT * FROM read_parquet('"
                        + builder.fileFor(dataset).toString().replace('\\', '/') + "')");
            }
            try (ResultSet rs = st.executeQuery(sql)) {
                List<List<Object>> out = new ArrayList<>();
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    List<Object> row = new ArrayList<>();
                    for (int i = 1; i <= n; i++) {
                        Object value = rs.getObject(i);
                        row.add(value instanceof java.sql.Date || value instanceof LocalDate ? value.toString() : value);
                    }
                    out.add(row);
                }
                return out;
            }
        }
    }

    private List<Object> issueChecks() throws Exception {
        return query("SELECT DISTINCT check_id FROM dq_issues ORDER BY 1").stream().map(r -> r.get(0)).toList();
    }

    @Test
    void fleetOfflineShareIsRatioOfSumsNotAverageOfUnitPercentages() throws Exception {
        gen("2024-01-01", "A", "1", 1200, 1200); // big unit fully down
        gen("2024-01-01", "A", "2", 600, 0);
        gen("2024-01-01", "B", "1", 200, 0);
        storeConsistent();

        builder.build();

        // 1200 / 2000 = 60%; the average of the unit percentages would be 33.3%
        assertThat(query("SELECT period::VARCHAR, has_data, source, capacity_mw, outage_mw, offline_share_pct, "
                + "units_reporting, units_fully_offline FROM metric_fleet_offline_daily"))
                .containsExactly(List.of("2024-01-01", true, "generator", 2000.0, 1200.0, 60.0, 3, 1));
    }

    @Test
    void consistentGrainsReconcileAndRaiseNoIssues() throws Exception {
        gen("2024-01-01", "A", "1", 1200.4, 300.25);
        gen("2024-01-01", "A", "2", 600.3, 0);
        gen("2024-01-01", "B", "1", 200.1, 200.1);
        storeConsistent();

        ModelReport report = builder.build();

        assertThat(query("SELECT status, max_capacity_gap_mw, max_outage_gap_mw FROM dq_reconciliation_daily"))
                .containsExactly(List.of("match", 0.0, 0.0));
        assertThat(report.issuesByCheck()).isEmpty();
        assertThat(report.rows()).containsEntry("fact_generator_outage", 3L).containsEntry("dim_facility", 2L)
                .containsEntry("dim_generator", 3L);
    }

    @Test
    void dayNobodyPublishedIsKeptInTheMetricAsARowWithoutData() throws Exception {
        gen("2024-01-01", "A", "1", 1000, 0);
        gen("2024-01-03", "A", "1", 1000, 500);
        storeConsistent();

        builder.build();

        assertThat(query("SELECT period::VARCHAR, has_data, offline_share_pct FROM metric_fleet_offline_daily "
                + "ORDER BY period")).containsExactly(
                        List.of("2024-01-01", true, 0.0),
                        Arrays.asList("2024-01-02", false, null),
                        List.of("2024-01-03", true, 50.0));
        assertThat(query("SELECT check_id, period::VARCHAR FROM dq_issues"))
                .containsExactly(List.of("missing_day", "2024-01-02"));
    }

    @Test
    void facilityThatDoesNotAddUpIsKeptAndTheGapIsReported() throws Exception {
        gen("2024-01-01", "A", "1", 1000, 0);
        gen("2024-01-01", "A", "2", 1000, 400);
        national.add(new OutageRow(LocalDate.parse("2024-01-01"), null, null, null, 2000, 400, 20.0));
        // facility route claims 50 MW more capacity and 100 MW more outage than its generators
        facility.add(new OutageRow(LocalDate.parse("2024-01-01"), "A", "Plant A", null, 2050, 500, 24.39));
        storeAll();

        builder.build();

        assertThat(query("SELECT capacity_mw, generator_capacity_mw, capacity_gap_mw, outage_gap_mw "
                + "FROM fact_facility_outage")).containsExactly(List.of(2050.0, 2000.0, 50.0, 100.0));
        assertThat(issueChecks()).containsExactly("facility_sum_mismatch", "fleet_total_mismatch");
        assertThat(query("SELECT status, max_capacity_gap_mw FROM dq_reconciliation_daily"))
                .containsExactly(List.of("mismatch", 50.0));
        // the metric is unaffected: it is computed from the generator grain
        assertThat(query("SELECT offline_share_pct FROM metric_fleet_offline_daily")).containsExactly(List.of(20.0));
    }

    @Test
    void generatorWithoutFacilityRowStillGetsADimensionRowAndIsFlagged() throws Exception {
        gen("2024-01-01", "A", "1", 1000, 0);
        gen("2024-01-01", "ORPHAN", "1", 500, 500);
        national.add(new OutageRow(LocalDate.parse("2024-01-01"), null, null, null, 1500, 500, 33.33));
        facility.add(new OutageRow(LocalDate.parse("2024-01-01"), "A", "Plant A", null, 1000, 0, 0.0));
        storeAll();

        builder.build();

        assertThat(query("SELECT facility_id, facility_name, in_facility_route, in_generator_route FROM dim_facility "
                + "ORDER BY 1")).containsExactly(
                        List.of("A", "Plant A", true, true),
                        List.of("ORPHAN", "Plant ORPHAN", false, true));
        assertThat(issueChecks()).containsExactly("fleet_total_mismatch", "generator_without_facility");
        assertThat(query("SELECT facility_id, generator_id FROM dq_issues WHERE check_id = 'generator_without_facility'"))
                .containsExactly(List.of("ORPHAN", "1"));
        // the orphan's capacity counts toward the fleet: the generator grain is the source of truth
        assertThat(query("SELECT capacity_mw, units_reporting FROM metric_fleet_offline_daily"))
                .containsExactly(List.of(1500.0, 2));
    }

    @Test
    void zeroCapacityGivesNoPercentageAndAReportedPercentThatCannotBeDerivedIsFlagged() throws Exception {
        gen("2024-01-01", "A", "1", 1000, 0);
        // what Indian Point 2 looked like in March 2020: no capacity, no outage, yet a percentage
        generator.add(new OutageRow(LocalDate.parse("2024-01-01"), "A", "Plant A", "2", 0, 0, 11.0));
        storeConsistent();

        builder.build();

        assertThat(query("SELECT generator_id, outage_pct, percent_outage_reported, is_full_outage "
                + "FROM fact_generator_outage ORDER BY 1")).containsExactly(
                        List.of("1", 0.0, 0.0, false),
                        Arrays.asList("2", null, 11.0, false));
        assertThat(issueChecks()).containsExactly("percent_not_derivable", "zero_capacity");
    }

    @Test
    void unitAtFullOutageForAYearIsFlaggedOnceAndRemovedFromTheAdjustedShare() throws Exception {
        LocalDate start = LocalDate.parse("2023-01-01");
        for (int i = 0; i < 400; i++) {
            if (i == 200) {
                continue; // a day nobody was published must not split the streak
            }
            String day = start.plusDays(i).toString();
            gen(day, "A", "1", 1000, 1000); // never comes back
            gen(day, "B", "1", 3000, i == 399 ? 300 : 0);
        }
        storeConsistent();

        builder.build();

        assertThat(query("SELECT check_id, period::VARCHAR, period_end::VARCHAR, facility_id, detail FROM dq_issues "
                + "WHERE check_id = 'long_full_outage'")).containsExactly(List.of("long_full_outage", "2023-01-01",
                        start.plusDays(399).toString(), "A", "399 consecutive reported days at 100% outage"));
        // last day: headline (1000 + 300) / 4000 = 32.5%; without the dead unit 300 / 3000 = 10%
        assertThat(query("SELECT offline_share_pct, long_outage_capacity_mw, offline_share_excl_long_outage_pct "
                + "FROM metric_fleet_offline_daily ORDER BY period DESC LIMIT 1"))
                .containsExactly(List.of(32.5, 1000.0, 10.0));
        // day 364 of the streak: not yet "long", so both shares are equal
        assertThat(query("SELECT offline_share_pct = offline_share_excl_long_outage_pct FROM "
                + "metric_fleet_offline_daily WHERE period = DATE '2023-12-31'")).containsExactly(List.of(true));
    }

    @Test
    void unitMissingFromSomePublishedDaysIsReportedWithTheSizeOfTheGap() throws Exception {
        for (String day : List.of("2024-01-01", "2024-01-02", "2024-01-03", "2024-01-04")) {
            gen(day, "A", "1", 1000, 0);
            if (!day.equals("2024-01-02") && !day.equals("2024-01-03")) {
                gen(day, "B", "1", 900, 0);
            }
        }
        storeConsistent();

        builder.build();

        assertThat(query("SELECT check_id, period::VARCHAR, period_end::VARCHAR, facility_id, detail FROM dq_issues"))
                .containsExactly(List.of("unit_absent", "2024-01-02", "2024-01-03", "B",
                        "2 published days without this unit"));
        assertThat(query("SELECT days_reported, days_absent FROM dim_generator WHERE facility_id = 'B'"))
                .containsExactly(List.of(2, 2));
        // fleet capacity shrinks on those days although nothing happened at the plant
        assertThat(query("SELECT capacity_mw FROM metric_fleet_offline_daily ORDER BY period"))
                .containsExactly(List.of(1900.0), List.of(1000.0), List.of(1000.0), List.of(1900.0));
    }

    @Test
    void buildFailsClearlyWithoutRawDataAndWritesNothing() {
        assertThatThrownBy(() -> builder.build()).isInstanceOf(ModelBuilder.ModelException.class)
                .hasMessageContaining("run the connector first");
        assertThat(Files.exists(dataDir.resolve("model"))).isFalse();
    }

    @Test
    void rebuildReplacesTheModelAndWritesAManifest() throws Exception {
        gen("2024-01-01", "A", "1", 1000, 0);
        storeConsistent();
        builder.build();
        national.clear();
        facility.clear();
        generator.clear();
        gen("2024-01-02", "A", "1", 1000, 250);
        storeConsistent();

        builder.build();

        assertThat(query("SELECT count(*) FROM metric_fleet_offline_daily")).containsExactly(List.of(2L));
        assertThat(Files.readString(dataDir.resolve("model/_manifest.json")))
                .contains("\"metric_fleet_offline_daily\" : 2", "builtAt");
        try (var files = Files.list(dataDir.resolve("model"))) {
            assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.endsWith(".tmp"));
        }
    }
}
