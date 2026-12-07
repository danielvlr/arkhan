package io.outageexplorer.api.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.duckdb.DuckDBConnection;
import org.springframework.stereotype.Component;

/**
 * Decides whether a piece of SQL is a single read-only SELECT, and finds every table it reads.
 *
 * <p>It does not look at the SQL text. It asks DuckDB to parse it ({@code json_serialize_sql})
 * and walks the resulting syntax tree. The engine that will run the query is the one that
 * decides what the query means, so a comment, a quoted identifier, odd casing or a table
 * buried in a subquery cannot make this class see something different from what gets executed.
 * A regular expression over the text would be guessing.
 *
 * <p>{@code json_serialize_sql} only serializes SELECT statements; anything else (INSERT, DROP,
 * ATTACH, COPY, SET, PRAGMA...) comes back as an error, which is the read-only rule.
 *
 * <p>The walk fails closed on table references: a node in a FROM position must be one of the
 * kinds listed in {@link #ALLOWED_TABLE_REFS}; any other kind (table functions such as
 * read_parquet, SHOW/DESCRIBE, PIVOT, or something a future DuckDB adds) is refused rather
 * than ignored.
 */
@Component
public class SqlInspector {

    /** What a query reads. Names are lower-cased, the way DuckDB resolves unquoted identifiers. */
    public record Inspection(Set<String> tables, Set<String> cteNames) {}

    /** FROM-clause node kinds that are safe: a named table, or pure composition of other refs. */
    private static final Set<String> ALLOWED_TABLE_REFS = Set.of("BASE_TABLE", "JOIN", "SUBQUERY", "EMPTY",
            "EXPRESSION_LIST");

    /**
     * Scalar functions that look outside the data. Belt and braces only: the sandbox the query
     * runs in has external access switched off, which is the real barrier.
     */
    private static final Set<String> DENIED_FUNCTIONS = Set.of("getenv", "current_setting", "read_text", "read_blob",
            "glob", "query", "query_table", "nextval", "currval");

    private final ObjectMapper json;
    private final DuckDBConnection parser;

    public SqlInspector(ObjectMapper json) throws SQLException {
        this.json = json;
        // A database with nothing in it, used only for its parser.
        this.parser = (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:");
        try (Statement st = parser.createStatement()) {
            st.execute("SET enable_external_access = false");
            st.execute("SET lock_configuration = true");
        }
    }

    public Inspection inspect(String sql) {
        JsonNode ast = parse(sql);
        if (ast.path("error").asBoolean(false)) {
            String type = ast.path("error_type").asText();
            throw new InvalidSqlException("not implemented".equals(type)
                    ? "Only SELECT statements are allowed"
                    : "SQL could not be parsed: " + ast.path("error_message").asText());
        }
        JsonNode statements = ast.path("statements");
        if (statements.size() != 1) {
            throw new InvalidSqlException("Exactly one statement is allowed, found " + statements.size());
        }
        Set<String> tables = new TreeSet<>();
        Set<String> ctes = new TreeSet<>();
        walk(statements.get(0), tables, ctes);
        return new Inspection(tables, ctes);
    }

    private JsonNode parse(String sql) {
        // The SQL is bound as a parameter: it is data for json_serialize_sql, never executed here.
        try (Connection connection = parser.duplicate();
                PreparedStatement ps = connection.prepareStatement("SELECT json_serialize_sql(?::VARCHAR)")) {
            ps.setString(1, sql);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return json.readTree(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new InvalidSqlException("SQL could not be parsed");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("DuckDB returned a syntax tree that is not JSON", e);
        }
    }

    private void walk(JsonNode node, Set<String> tables, Set<String> ctes) {
        if (node.isArray()) {
            node.forEach(child -> walk(child, tables, ctes));
            return;
        }
        if (!node.isObject()) {
            return;
        }
        // Table references are the only syntax-tree nodes that carry both "alias" and "sample"
        // (expressions have no "sample", query nodes have no "alias").
        if (node.has("alias") && node.has("sample") && node.has("type")) {
            String kind = node.get("type").asText();
            if (!ALLOWED_TABLE_REFS.contains(kind)) {
                throw new InvalidSqlException("This kind of FROM clause is not allowed: "
                        + kind.toLowerCase(Locale.ROOT).replace('_', ' '));
            }
            if (kind.equals("BASE_TABLE")) {
                String catalog = node.path("catalog_name").asText("");
                String schema = node.path("schema_name").asText("");
                String table = node.path("table_name").asText("");
                // Only the default schema: information_schema, pg_catalog and attached databases
                // describe the engine, not the data.
                if (!catalog.isEmpty() || !(schema.isEmpty() || schema.equalsIgnoreCase("main"))) {
                    throw new InvalidSqlException("Qualified table names are not allowed: "
                            + (catalog.isEmpty() ? "" : catalog + ".") + schema + "." + table);
                }
                tables.add(table.toLowerCase(Locale.ROOT));
            }
        }
        if ("FUNCTION".equals(node.path("class").asText())) {
            String function = node.path("function_name").asText("").toLowerCase(Locale.ROOT);
            if (DENIED_FUNCTIONS.contains(function)) {
                throw new InvalidSqlException("Function not allowed: " + function);
            }
        }
        JsonNode cteMap = node.path("cte_map").path("map");
        if (cteMap.isArray()) {
            cteMap.forEach(entry -> ctes.add(entry.path("key").asText().toLowerCase(Locale.ROOT)));
        }
        node.elements().forEachRemaining(child -> walk(child, tables, ctes));
    }

    @PreDestroy
    void close() throws SQLException {
        parser.close();
    }
}
