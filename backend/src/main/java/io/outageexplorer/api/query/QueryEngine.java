package io.outageexplorer.api.query;

import io.outageexplorer.api.AppProperties;
import io.outageexplorer.api.catalog.Catalog;
import io.outageexplorer.api.catalog.DatasetDef;
import io.outageexplorer.api.security.AccessPolicy;
import io.outageexplorer.api.security.Role;
import io.outageexplorer.connector.ConnectorConfig;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.duckdb.DuckDBConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Holds the data that queries run against: one sealed in-memory DuckDB database ("sandbox")
 * per distinct set of readable datasets.
 *
 * <p>A sandbox is built by copying into memory exactly the datasets {@link AccessPolicy} lets
 * a role read, and then switching off external access and locking the configuration. After
 * that, a query running in it cannot name a dataset the role may not read (the table is not
 * there), cannot read or write a file, cannot attach a database or load an extension, and
 * cannot switch any of that back on.
 *
 * <p>This is the second barrier, not the first. {@link QueryService} checks every table a
 * query references before running it; the sandbox is what still holds if that check has a bug.
 *
 * <p>Copying into memory (about 1.2 million rows) also means the Parquet files are not held
 * open, so a refresh can replace them, including on Windows, and then call {@link #reload()}.
 */
@Component
public class QueryEngine {

    public record Column(String name, String type) {}

    public record TableInfo(List<Column> columns, long rowCount) {}

    private record State(Map<Role, DuckDBConnection> sandboxes, Map<String, TableInfo> tables, Instant loadedAt) {}

    private static final Logger log = LoggerFactory.getLogger(QueryEngine.class);

    private final AppProperties properties;
    private final Catalog catalog;
    private final AccessPolicy policy;
    private final Path modelDir;
    private final List<Runnable> reloadListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile State state;

    public QueryEngine(AppProperties properties, Catalog catalog, AccessPolicy policy) {
        this.properties = properties;
        this.catalog = catalog;
        this.policy = policy;
        Path dataDir = properties.dataDir() == null || properties.dataDir().isBlank()
                ? ConnectorConfig.dataDir(Map.of())
                : Path.of(properties.dataDir());
        this.modelDir = dataDir.resolve("model");
        reload();
    }

    public Path dataDir() {
        return modelDir.getParent();
    }

    /** Rebuilds every sandbox from the Parquet files and swaps them in. Queries in flight finish on the old ones. */
    public synchronized void reload() {
        Map<Set<String>, DuckDBConnection> bySet = new HashMap<>();
        Map<Role, DuckDBConnection> sandboxes = new EnumMap<>(Role.class);
        Map<String, TableInfo> tables = new LinkedHashMap<>();
        try {
            for (Role role : Role.values()) {
                Set<String> readable = new TreeSet<>();
                for (DatasetDef dataset : catalog.all()) {
                    if (policy.canRead(role, dataset) && Files.isRegularFile(fileFor(dataset))) {
                        readable.add(dataset.name());
                    }
                }
                // Roles that may read exactly the same datasets share one sandbox.
                DuckDBConnection sandbox = bySet.get(readable);
                if (sandbox == null) {
                    sandbox = buildSandbox(readable, tables);
                    bySet.put(readable, sandbox);
                }
                sandboxes.put(role, sandbox);
            }
        } catch (SQLException e) {
            bySet.values().forEach(QueryEngine::closeQuietly);
            throw new IllegalStateException("Could not load the datasets from " + modelDir + ": " + e.getMessage(), e);
        }
        State previous = state;
        state = new State(sandboxes, tables, Instant.now());
        if (previous != null) {
            // Closing the root connection does not kill queries running on duplicates of it.
            previous.sandboxes().values().stream().distinct().forEach(QueryEngine::closeQuietly);
        }
        log.info("Query engine loaded {} datasets from {}", tables.size(), modelDir);
        reloadListeners.forEach(Runnable::run);
    }

    /** Registers something to run after every reload (the data-health metrics). */
    public void onReload(Runnable listener) {
        reloadListeners.add(listener);
    }

    private DuckDBConnection buildSandbox(Set<String> datasets, Map<String, TableInfo> tables) throws SQLException {
        DuckDBConnection root = (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:");
        try (Statement st = root.createStatement()) {
            st.execute("SET threads = " + properties.query().threads());
            st.execute("SET memory_limit = '" + properties.query().memoryLimit().replace("'", "") + "'");
            for (String name : datasets) {
                DatasetDef dataset = catalog.find(name).orElseThrow();
                String path = fileFor(dataset).toAbsolutePath().toString().replace('\\', '/').replace("'", "''");
                st.execute("CREATE TABLE " + name + " AS SELECT * FROM read_parquet('" + path + "')");
                if (!tables.containsKey(name)) {
                    tables.put(name, describe(st, name));
                }
            }
            // Seal it. From here on no statement on this database can reach the filesystem or the
            // network, and neither setting can be changed back.
            st.execute("SET enable_external_access = false");
            st.execute("SET lock_configuration = true");
        } catch (SQLException e) {
            closeQuietly(root);
            throw e;
        }
        return root;
    }

    private static TableInfo describe(Statement st, String table) throws SQLException {
        List<Column> columns = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("DESCRIBE " + table)) {
            while (rs.next()) {
                columns.add(new Column(rs.getString("column_name"), rs.getString("column_type")));
            }
        }
        try (ResultSet rs = st.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return new TableInfo(columns, rs.getLong(1));
        }
    }

    private Path fileFor(DatasetDef dataset) {
        return modelDir.resolve(dataset.name() + ".parquet");
    }

    /** A new connection into the sandbox of the given role. The caller closes it. */
    public Connection connect(Role role) throws SQLException {
        return state.sandboxes().get(role).duplicate();
    }

    /** Column types and row count of a loaded dataset; empty if its file does not exist yet. */
    public Optional<TableInfo> info(String dataset) {
        return Optional.ofNullable(state.tables().get(dataset));
    }

    public Instant loadedAt() {
        return state.loadedAt();
    }

    @PreDestroy
    void close() {
        state.sandboxes().values().stream().distinct().forEach(QueryEngine::closeQuietly);
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // nothing useful to do with a failure to close an in-memory database
        }
    }
}
