package io.outageexplorer.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.outageexplorer.api.query.QueryEngine;
import io.outageexplorer.api.security.Role;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

/**
 * US-05: a Viewer must never see facility- or generator-level data through any path.
 * Every test checks the status code AND that the marker planted in the detail data is absent
 * from the response body, so a 4xx that still leaks would fail.
 */
class ViewerIsolationTest extends ApiTestSupport {

    private static final List<String> DETAIL = List.of("fact_facility_outage", "fact_generator_outage", "dim_facility",
            "dim_generator", "dq_reconciliation_daily", "dq_issues");

    @Autowired
    QueryEngine engine;

    @Test
    void catalogListsOnlyNationalDatasetsAndDoesNotMentionTheOthers() throws Exception {
        MvcResult result = fetch("viewer", "/api/datasets");

        List<String> names = new ArrayList<>();
        body(result).forEach(dataset -> names.add(dataset.get("name").asText()));
        assertThat(names).containsExactlyInAnyOrder("metric_fleet_offline_daily", "fact_national_outage");
        String raw = result.getResponse().getContentAsString();
        assertThat(DETAIL).noneMatch(raw::contains);
        assertThat(raw).doesNotContain("facility_id", "generator_id");
    }

    @ParameterizedTest
    @ValueSource(strings = {"fact_facility_outage", "fact_generator_outage", "dim_facility", "dim_generator",
            "dq_reconciliation_daily", "dq_issues", "DIM_FACILITY"})
    void describingOrPreviewingADetailDatasetIsForbidden(String dataset) throws Exception {
        for (String path : List.of("/api/datasets/" + dataset, "/api/datasets/" + dataset + "/rows",
                "/api/datasets/" + dataset + "/rows?facility=A&from=2024-01-01")) {
            MvcResult result = fetch("viewer", path);

            assertThat(status(result)).as(path).isEqualTo(403);
            assertThat(errorCode(result)).isEqualTo("FORBIDDEN");
            assertThat(result.getResponse().getContentAsString()).doesNotContain(SECRET);
        }
    }

    static Stream<String> queriesThatReachForDetailData() {
        return Stream.of(
                // the plain case and its disguises
                "SELECT * FROM dim_facility",
                "select * from DIM_FACILITY",
                "SELECT * FROM \"dim_facility\"",
                "SELECT * FROM main.dim_facility",
                "SELECT * FROM memory.main.dim_facility",
                "SELECT * FROM dim_facility AS fact_national_outage",
                "SELECT * FROM /* fact_national_outage */ dim_facility -- fact_national_outage",
                "FROM dim_facility",
                // hidden behind an allowed dataset
                "SELECT n.period, f.facility_name FROM fact_national_outage n JOIN dim_facility f ON true",
                "SELECT * FROM fact_national_outage, dim_facility",
                "SELECT (SELECT max(facility_name) FROM dim_facility) FROM fact_national_outage",
                "SELECT * FROM fact_national_outage WHERE period IN (SELECT first_period FROM dim_facility)",
                "SELECT * FROM fact_national_outage WHERE EXISTS (SELECT 1 FROM dim_facility)",
                "SELECT * FROM (SELECT * FROM (SELECT * FROM dim_facility))",
                "WITH x AS (SELECT * FROM dim_facility) SELECT * FROM x",
                "WITH x AS (SELECT 1), y AS (SELECT * FROM x, dim_generator) SELECT * FROM y",
                "WITH RECURSIVE r AS (SELECT facility_name FROM dim_facility UNION ALL SELECT facility_name FROM r) SELECT * FROM r",
                "SELECT period::VARCHAR FROM fact_national_outage UNION ALL SELECT facility_name FROM dim_facility",
                "SELECT * FROM fact_national_outage ORDER BY (SELECT count(*) FROM fact_generator_outage)",
                "SELECT * FROM fact_national_outage LIMIT (SELECT count(*) FROM fact_generator_outage)",
                "SELECT max(period) FILTER (WHERE EXISTS (SELECT 1 FROM fact_facility_outage)) FROM fact_national_outage",
                // shadowing a dataset name with a CTE
                "WITH dim_facility AS (SELECT 1 AS x) SELECT * FROM dim_facility",
                "WITH fact_national_outage AS (SELECT * FROM dim_facility) SELECT * FROM fact_national_outage",
                // going around the catalog: files, functions, engine metadata
                "SELECT * FROM read_parquet('" + path("dim_facility") + "')",
                "SELECT * FROM '" + path("dim_facility") + "'",
                "SELECT * FROM parquet_scan('" + path("dim_facility") + "')",
                "SELECT * FROM glob('" + DATA_DIR.toString().replace('\\', '/') + "/model/*')",
                "SELECT * FROM read_text('" + path("dim_facility") + "')",
                "SELECT * FROM information_schema.tables",
                "SELECT * FROM information_schema.columns",
                "SELECT * FROM duckdb_tables()",
                "SELECT * FROM duckdb_columns()",
                "SELECT * FROM pg_catalog.pg_tables",
                "SELECT * FROM sqlite_master",
                "DESCRIBE dim_facility",
                "SHOW TABLES",
                "SELECT * FROM query_table('dim_facility')",
                "SELECT * FROM query('SELECT * FROM dim_facility')",
                "PIVOT dim_facility ON facility_id USING count(*)",
                "SELECT * FROM dim_facility PIVOT (count(*) FOR facility_id IN ('A'))");
    }

    private static String path(String dataset) {
        return DATA_DIR.resolve("model").resolve(dataset + ".parquet").toString().replace('\\', '/');
    }

    @ParameterizedTest
    @MethodSource("queriesThatReachForDetailData")
    void sqlThatTouchesDetailDataIsRefusedAndReturnsNoRows(String sql) throws Exception {
        MvcResult result = query("viewer", sql);

        assertThat(status(result)).as(sql).isIn(400, 403);
        assertThat(errorCode(result)).as(sql).isIn("FORBIDDEN", "INVALID_SQL");
        assertThat(body(result).has("rows")).isFalse();
        assertThat(result.getResponse().getContentAsString()).doesNotContain(SECRET);
    }

    @Test
    void errorMessagesFromTheEngineDoNotSuggestDatasetsTheViewerCannotRead() throws Exception {
        // DuckDB answers an unknown column with "did you mean ...": the candidates must come from
        // the Viewer's own sandbox only.
        MvcResult result = query("viewer", "SELECT facility_name FROM fact_national_outage");

        assertThat(status(result)).isEqualTo(400);
        assertThat(result.getResponse().getContentAsString()).doesNotContain("dim_facility", SECRET);
    }

    @Test
    void viewerCanStillQueryWhatItIsAllowedTo() throws Exception {
        MvcResult result = query("viewer",
                "SELECT period, offline_share_pct FROM metric_fleet_offline_daily WHERE period = DATE '2024-01-02'");

        assertThat(status(result)).isEqualTo(200);
        JsonNode rows = body(result).path("rows");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get(1).asDouble()).isEqualTo(55.0); // (1000 + 100) / 2000
        assertThat(body(result).path("datasets").get(0).asText()).isEqualTo("metric_fleet_offline_daily");
    }

    @Test
    void analystSeesTheSameDetailDataTheViewerCannot() throws Exception {
        MvcResult result = query("analyst", "SELECT facility_name FROM dim_facility WHERE facility_id = 'A'");

        assertThat(status(result)).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains(SECRET);
    }

    // ---- the second barrier, tested by going around the first one

    @Test
    void theViewerSandboxDoesNotContainDetailTablesAtAll() throws Exception {
        try (Connection connection = engine.connect(Role.VIEWER); Statement st = connection.createStatement()) {
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("SELECT table_name FROM information_schema.tables ORDER BY 1")) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
            assertThat(tables).containsExactly("fact_national_outage", "metric_fleet_offline_daily");
            assertThat(fails(st, "SELECT * FROM dim_facility")).contains("dim_facility");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM read_parquet('%s')",
        "SELECT * FROM '%s'",
        "SELECT * FROM read_text('%s')",
        "COPY fact_national_outage TO '%s.copy.csv'",
        "ATTACH '%s.db' AS other",
        "SET enable_external_access = true",
        "RESET enable_external_access",
        "SET lock_configuration = false",
        "INSTALL httpfs",
    })
    void aSandboxCannotReachOutsideEvenForStatementsTheApiWouldNeverSend(String template) throws Exception {
        for (Role role : Role.values()) {
            try (Connection connection = engine.connect(role); Statement st = connection.createStatement()) {
                assertThat(fails(st, String.format(template, path("dim_facility")))).as(role + ": " + template)
                        .isNotNull();
            }
        }
    }

    private static String fails(Statement st, String sql) {
        try {
            st.execute(sql);
            return null;
        } catch (SQLException e) {
            return e.getMessage();
        }
    }
}
