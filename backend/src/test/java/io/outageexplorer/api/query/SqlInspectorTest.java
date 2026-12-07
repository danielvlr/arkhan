package io.outageexplorer.api.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The table-finding logic on its own, without Spring: fast to run and to step through. */
class SqlInspectorTest {

    private static SqlInspector inspector;

    @BeforeAll
    static void setUp() throws SQLException {
        inspector = new SqlInspector(new ObjectMapper());
    }

    @AfterAll
    static void tearDown() throws SQLException {
        inspector.close();
    }

    @Test
    void findsATableWhereverItIsReferenced() {
        SqlInspector.Inspection inspection = inspector.inspect("""
                WITH recent AS (SELECT * FROM in_cte WHERE k IN (SELECT k FROM in_cte_subquery))
                SELECT a.x, (SELECT max(y) FROM in_scalar_subquery), count(*) FILTER (WHERE EXISTS (SELECT 1 FROM in_filter))
                FROM in_from a
                JOIN in_join b ON a.k = b.k AND b.k > (SELECT min(k) FROM in_join_condition)
                LEFT JOIN (SELECT * FROM in_derived_table) c USING (k)
                CROSS JOIN recent
                WHERE a.k NOT IN (SELECT k FROM in_where)
                GROUP BY ALL
                HAVING count(*) > (SELECT count(*) FROM in_having)
                QUALIFY row_number() OVER (ORDER BY (SELECT 1 FROM in_window)) = 1
                UNION ALL
                SELECT * FROM in_union
                ORDER BY (SELECT 1 FROM in_order_by)
                LIMIT (SELECT 1 FROM in_limit)
                """);

        assertThat(inspection.tables()).containsExactlyInAnyOrder("in_cte", "in_cte_subquery", "in_scalar_subquery",
                "in_filter", "in_from", "in_join", "in_join_condition", "in_derived_table", "recent", "in_where",
                "in_having", "in_window", "in_union", "in_order_by", "in_limit");
        assertThat(inspection.cteNames()).containsExactly("recent");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "SELECT * FROM Dim_Facility | dim_facility",
        "SELECT * FROM \"DIM_FACILITY\" | dim_facility",
        "SELECT * FROM main.dim_facility | dim_facility",
        "SELECT * FROM dim_facility AS innocent | dim_facility",
        "SELECT * FROM dim_facility innocent(a, b) | dim_facility",
        "SELECT * /* FROM other */ FROM dim_facility -- FROM other | dim_facility",
        "SELECT 'FROM other' FROM dim_facility | dim_facility",
        "FROM dim_facility | dim_facility",
        "SELECT * FROM dim_facility TABLESAMPLE 10% | dim_facility",
    })
    void seesThroughCasingQuotingAliasesAndComments(String sql, String expected) {
        assertThat(inspector.inspect(sql).tables()).containsExactly(expected);
    }

    @Test
    void aQueryWithoutTablesIsFine() {
        assertThat(inspector.inspect("SELECT 1 + 1 AS two").tables()).isEmpty();
        assertThat(inspector.inspect("SELECT * FROM (VALUES (1), (2)) v(x)").tables()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "DROP TABLE t | Only SELECT statements are allowed",
        "INSERT INTO t VALUES (1) | Only SELECT statements are allowed",
        "COPY t TO 'f' | Only SELECT statements are allowed",
        "ATTACH 'f' | Only SELECT statements are allowed",
        "SET threads = 1 | Only SELECT statements are allowed",
        "SELECT 1; SELECT 2 | Exactly one statement is allowed, found 2",
        "SELECT 1; DROP TABLE t | Only SELECT statements are allowed",
        "SELEC 1 | SQL could not be parsed",
        "SELECT * FROM read_parquet('f') | table function",
        "SELECT * FROM read_csv('f') | table function",
        "SELECT * FROM range(10) | table function",
        "SELECT * FROM duckdb_settings() | table function",
        "SELECT * FROM t, LATERAL read_parquet('f') | table function",
        "DESCRIBE t | show ref",
        "SHOW TABLES | show ref",
        "SELECT * FROM t PIVOT (count(*) FOR k IN ('a')) | pivot",
        "SELECT * FROM information_schema.tables | Qualified table names are not allowed",
        "SELECT * FROM other_db.main.t | Qualified table names are not allowed",
        "SELECT * FROM pg_catalog.pg_tables | Qualified table names are not allowed",
        "SELECT getenv('HOME') | Function not allowed: getenv",
        "SELECT (SELECT GETENV('HOME')) FROM t | Function not allowed: getenv",
        "SELECT current_setting('threads') | Function not allowed: current_setting",
    })
    void refuses(String sql, String expectedMessage) {
        assertThatThrownBy(() -> inspector.inspect(sql)).isInstanceOf(InvalidSqlException.class)
                .hasMessageContaining(expectedMessage);
    }

    @Test
    void aFileNameInFromIsReportedAsATableSoTheCatalogCheckRejectsIt() {
        // DuckDB would happily read this file; here it is just a table name that no catalog has.
        assertThat(inspector.inspect("SELECT * FROM 'data/model/dim_facility.parquet'").tables())
                .containsExactly("data/model/dim_facility.parquet");
    }
}
