package io.outageexplorer.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MvcResult;

class QueryApiTest extends ApiTestSupport {

    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO dim_facility SELECT * FROM dim_facility",
        "UPDATE dim_facility SET facility_name = 'x'",
        "DELETE FROM fact_national_outage",
        "TRUNCATE fact_national_outage",
        "DROP TABLE dim_facility",
        "CREATE TABLE t AS SELECT 1",
        "CREATE OR REPLACE VIEW dim_facility AS SELECT 1",
        "ALTER TABLE dim_facility ADD COLUMN x INTEGER",
        "COPY dim_facility TO 'out.csv'",
        "COPY (SELECT 1) TO 'out.csv'",
        "EXPORT DATABASE 'dump'",
        "ATTACH 'other.db' AS other",
        "INSTALL httpfs",
        "LOAD httpfs",
        "SET enable_external_access = true",
        "PRAGMA database_list",
        "CALL pragma_version()",
        "BEGIN",
        "COMMIT",
        "CHECKPOINT",
        "VACUUM",
        "EXPLAIN ANALYZE DELETE FROM dim_facility",
        "PREPARE p AS DELETE FROM dim_facility",
        "SELECT 1; DROP TABLE dim_facility",
        "SELECT * FROM dim_facility; DELETE FROM dim_facility",
        "DROP TABLE dim_facility; SELECT 1",
        "SELECT 1; SELECT 2",
    })
    void anythingThatIsNotOneSelectIsRefused(String sql) throws Exception {
        // Sent as Admin: the read-only rule holds for the most privileged role too.
        MvcResult result = query("admin", sql);

        assertThat(status(result)).as(sql).isEqualTo(400);
        assertThat(errorCode(result)).as(sql).isEqualTo("INVALID_SQL");
        // and nothing changed
        assertThat(body(query("admin", "SELECT count(*) FROM dim_facility")).path("rows").get(0).get(0).asInt())
                .isEqualTo(2);
        assertThat(body(query("admin", "SELECT count(*) FROM fact_national_outage")).path("rows").get(0).get(0)
                .asInt()).isGreaterThanOrEqualTo(10);
    }

    @Test
    void analystCanJoinAggregateAndUseCtesAndSubqueries() throws Exception {
        MvcResult result = query("analyst", """
                WITH daily AS (
                    SELECT g.period, f.facility_name, sum(g.outage_mw) AS outage_mw
                    FROM fact_generator_outage g
                    JOIN dim_facility f USING (facility_id)
                    GROUP BY g.period, f.facility_name
                )
                SELECT facility_name, count(*) AS days, max(outage_mw) AS worst
                FROM daily
                WHERE period <= (SELECT max(period) FROM fact_national_outage WHERE period < DATE '2024-01-11')
                GROUP BY facility_name
                ORDER BY facility_name
                """);

        assertThat(status(result)).isEqualTo(200);
        JsonNode body = body(result);
        assertThat(body.path("columns").get(0).path("name").asText()).isEqualTo("facility_name");
        assertThat(body.path("columns").get(1).path("type").asText()).isEqualTo("BIGINT");
        assertThat(body.path("rows").toString()).isEqualTo("[[\"Plant Beta\",10,100.0],[\"" + SECRET + "\",10,1000.0]]");
        assertThat(body.path("datasets").toString())
                .isEqualTo("[\"dim_facility\",\"fact_generator_outage\",\"fact_national_outage\"]");
    }

    @Test
    void resultsAreCappedAndSaySo() throws Exception {
        JsonNode body = body(query("analyst", "SELECT * FROM fact_generator_outage ORDER BY period"));

        assertThat(body.path("rowCount").asInt()).isEqualTo(5); // app.query.max-rows in tests
        assertThat(body.path("truncated").asBoolean()).isTrue();
        assertThat(body.path("maxRows").asInt()).isEqualTo(5);

        JsonNode small = body(query("analyst", "SELECT * FROM dim_facility"));
        assertThat(small.path("rowCount").asInt()).isEqualTo(2);
        assertThat(small.path("truncated").asBoolean()).isFalse();
    }

    @Test
    void aQueryThatRunsTooLongIsCancelled() throws Exception {
        MvcResult result = query("analyst",
                "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t) SELECT count(*) FROM t");

        assertThat(status(result)).isEqualTo(408);
        assertThat(errorCode(result)).isEqualTo("QUERY_TIMEOUT");
        // the engine is still usable afterwards
        assertThat(status(query("analyst", "SELECT 1"))).isEqualTo(200);
    }

    @Test
    void datesComeBackAsIsoStringsAndNullsAsNull() throws Exception {
        JsonNode rows = body(query("analyst",
                "SELECT period, NULL AS nothing, has_data, capacity_mw FROM metric_fleet_offline_daily ORDER BY period LIMIT 1"))
                .path("rows");

        assertThat(rows.toString()).isEqualTo("[[\"2024-01-01\",null,true,2000.0]]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELEC 1", "SELECT * FROM", "SELECT * FROM no_such_dataset", "SELECT no_such_column FROM dim_facility",
            "SELECT getenv('EIA_API_KEY')", "SELECT current_setting('memory_limit')"})
    void badSqlIsAClientErrorWithAMessage(String sql) throws Exception {
        MvcResult result = query("analyst", sql);

        assertThat(status(result)).as(sql).isEqualTo(400);
        assertThat(errorCode(result)).isIn("INVALID_SQL", "QUERY_FAILED");
        assertThat(body(result).path("error").path("message").asText()).isNotBlank();
    }

    @Test
    void emptyAndOversizedSqlAreRefused() throws Exception {
        assertThat(status(query("analyst", "   "))).isEqualTo(400);
        assertThat(errorCode(query("analyst", "SELECT '" + "x".repeat(20_000) + "'"))).isEqualTo("INVALID_SQL");
    }
}
