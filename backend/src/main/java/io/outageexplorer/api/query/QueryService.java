package io.outageexplorer.api.query;

import io.outageexplorer.api.AppProperties;
import io.outageexplorer.api.catalog.Catalog;
import io.outageexplorer.api.catalog.DatasetDef;
import io.outageexplorer.api.error.ApiException;
import io.outageexplorer.api.monitoring.AppMetrics;
import io.outageexplorer.api.query.QueryEngine.Column;
import io.outageexplorer.api.security.AccessPolicy;
import io.outageexplorer.api.security.AppUser;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * The SQL capability. The order of the steps is the security argument, so it is spelled out:
 *
 * <ol>
 *   <li>Parse. Must be exactly one SELECT ({@link SqlInspector}). Nothing has touched data yet.</li>
 *   <li>Resolve every table the query references against the catalog. A name that is neither
 *       a catalog dataset nor a CTE defined in the query is refused.</li>
 *   <li>Authorize every one of those datasets for this user ({@link AccessPolicy}). One
 *       forbidden dataset anywhere in the query, in a join, a subquery or a CTE, refuses all of it.</li>
 *   <li>Only then execute, inside the sandbox built for the user's role, in a transaction that
 *       is always rolled back, with a timeout and a cap on rows returned.</li>
 * </ol>
 */
@Service
public class QueryService {

    public record QueryResult(List<Column> columns, List<List<Object>> rows, int rowCount, boolean truncated,
            int maxRows, long elapsedMs, Set<String> datasets) {}

    private static final Logger log = LoggerFactory.getLogger(QueryService.class);

    private final SqlInspector inspector;
    private final Catalog catalog;
    private final AccessPolicy policy;
    private final QueryEngine engine;
    private final AppProperties.Query limits;
    private final AppMetrics metrics;

    public QueryService(SqlInspector inspector, Catalog catalog, AccessPolicy policy, QueryEngine engine,
            AppProperties properties, AppMetrics metrics) {
        this.metrics = metrics;
        this.inspector = inspector;
        this.catalog = catalog;
        this.policy = policy;
        this.engine = engine;
        this.limits = properties.query();
    }

    public QueryResult run(AppUser user, String sql) {
        long started = System.nanoTime();
        String outcome = "failed";
        try {
            QueryResult result = execute(user, sql);
            outcome = "ok";
            return result;
        } catch (ApiException e) {
            outcome = switch (e.code()) {
                case "FORBIDDEN" -> "forbidden";
                case "INVALID_SQL" -> "invalid";
                case "QUERY_TIMEOUT" -> "timeout";
                default -> "failed";
            };
            throw e;
        } finally {
            metrics.query(user.role().name(), outcome, java.time.Duration.ofNanos(System.nanoTime() - started));
        }
    }

    private QueryResult execute(AppUser user, String sql) {
        if (sql == null || sql.isBlank()) {
            throw new InvalidSqlException("SQL is empty");
        }
        if (sql.length() > limits.maxSqlLength()) {
            throw new InvalidSqlException("SQL is longer than " + limits.maxSqlLength() + " characters");
        }

        // 1. parse
        SqlInspector.Inspection inspection = inspector.inspect(sql);

        // 2. resolve
        for (String cte : inspection.cteNames()) {
            // If a CTE could shadow a dataset name, "is this reference the CTE or the dataset?" would
            // depend on scoping rules this code would have to re-implement. Forbidding the collision
            // makes every reference unambiguous.
            if (catalog.find(cte).isPresent()) {
                throw new InvalidSqlException("A CTE cannot be named like a dataset: " + cte);
            }
        }
        List<DatasetDef> referenced = new ArrayList<>();
        for (String table : inspection.tables()) {
            if (inspection.cteNames().contains(table)) {
                continue;
            }
            referenced.add(catalog.find(table)
                    .orElseThrow(() -> new InvalidSqlException("Unknown dataset: " + table)));
        }

        // 3. authorize, all of them, before anything runs
        Set<String> datasets = new TreeSet<>();
        for (DatasetDef dataset : referenced) {
            policy.requireRead(user, dataset);
            datasets.add(dataset.name());
        }
        for (String dataset : datasets) {
            if (engine.info(dataset).isEmpty()) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "DATA_NOT_LOADED",
                        "Dataset '" + dataset + "' has no data yet; an Admin needs to run a refresh");
            }
        }

        // 4. execute
        long started = System.nanoTime();
        try (Connection connection = engine.connect(user.role())) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(limits.timeoutSeconds());
                try (ResultSet rs = statement.executeQuery(sql)) {
                    List<Column> columns = Rows.columns(rs);
                    List<List<Object>> rows = new ArrayList<>();
                    boolean truncated = false;
                    while (rs.next()) {
                        if (rows.size() == limits.maxRows()) {
                            truncated = true;
                            break;
                        }
                        rows.add(Rows.row(rs, columns.size()));
                    }
                    long elapsedMs = (System.nanoTime() - started) / 1_000_000;
                    log.info("QUERY user={} role={} datasets={} rows={} truncated={} ms={}", user.username(),
                            user.role(), datasets, rows.size(), truncated, elapsedMs);
                    return new QueryResult(columns, rows, rows.size(), truncated, limits.maxRows(), elapsedMs,
                            datasets);
                }
            } finally {
                // Nothing a query does may outlive it, even if a write somehow got past the parser.
                connection.rollback();
            }
        } catch (SQLException e) {
            String message = engineMessage(e);
            if (message.contains("INTERRUPT")) {
                log.warn("QUERY TIMEOUT user={} datasets={}", user.username(), datasets);
                throw new ApiException(HttpStatus.REQUEST_TIMEOUT, "QUERY_TIMEOUT",
                        "The query ran longer than " + limits.timeoutSeconds() + " seconds and was cancelled");
            }
            throw new ApiException(HttpStatus.BAD_REQUEST, "QUERY_FAILED", message);
        }
    }

    /** DuckDB's JDBC driver prefixes a generic line; the useful text follows "Error: ". */
    static String engineMessage(SQLException e) {
        String message = e.getMessage() == null ? "query failed" : e.getMessage();
        int marker = message.indexOf("\nError: ");
        return (marker >= 0 ? message.substring(marker + 8) : message).strip();
    }
}
