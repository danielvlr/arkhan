package io.outageexplorer.tools;

import io.outageexplorer.connector.ConnectorConfig;
import io.outageexplorer.connector.DotEnv;
import io.outageexplorer.connector.ParquetStore;
import io.outageexplorer.model.ModelBuilder;
import io.outageexplorer.connector.Route;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs SQL against the stored Parquet and prints the result, so every number in FINDINGS.md
 * can be reproduced: {@code SqlCli <file.sql | "SELECT ...">}.
 *
 * <p>The raw routes are exposed as views {@code raw_national}, {@code raw_facility} and
 * {@code raw_generator}, and the model datasets (once built) under their own names. A file may hold several statements separated by lines containing only
 * {@code ;}. Lines starting with {@code --} are printed as headings.
 */
public final class SqlCli {

    private SqlCli() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("usage: SqlCli <file.sql | \"SELECT ...\">");
            System.exit(3);
        }
        Path dataDir = ConnectorConfig.dataDir(DotEnv.load(Path.of(""), System.getenv()));
        String input = Files.isRegularFile(Path.of(args[0])) ? Files.readString(Path.of(args[0]))
                : String.join(" ", args);
        ParquetStore store = new ParquetStore(dataDir);
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:"); Statement st = db.createStatement()) {
            for (Route route : Route.values()) {
                // A route with nothing stored yet gets no view, rather than a view that fails to create.
                if (!store.partitions(route).isEmpty()) {
                    st.execute("CREATE VIEW raw_" + route.datasetName() + " AS SELECT * FROM "
                            + store.scanSql(route));
                }
            }
            for (String dataset : ModelBuilder.DATASETS) {
                Path file = dataDir.resolve("model").resolve(dataset + ".parquet");
                if (Files.isRegularFile(file)) {
                    st.execute("CREATE VIEW " + dataset + " AS SELECT * FROM read_parquet('"
                            + file.toAbsolutePath().toString().replace('\\', '/').replace("'", "''") + "')");
                }
            }
            for (String statement : input.split("(?m)^\\s*;\\s*$")) {
                if (statement.isBlank()) {
                    continue;
                }
                statement.lines().filter(l -> l.startsWith("--")).forEach(System.out::println);
                if (!st.execute(statement)) {
                    continue;
                }
                try (ResultSet rs = st.getResultSet()) {
                    print(rs);
                }
            }
        }
    }

    private static void print(ResultSet rs) throws Exception {
        ResultSetMetaData meta = rs.getMetaData();
        int n = meta.getColumnCount();
        List<String[]> rows = new ArrayList<>();
        String[] header = new String[n];
        int[] width = new int[n];
        for (int i = 0; i < n; i++) {
            header[i] = meta.getColumnLabel(i + 1);
            width[i] = header[i].length();
        }
        while (rs.next()) {
            String[] row = new String[n];
            for (int i = 0; i < n; i++) {
                Object value = rs.getObject(i + 1);
                row[i] = value == null ? "NULL" : value.toString();
                width[i] = Math.max(width[i], row[i].length());
            }
            rows.add(row);
        }
        StringBuilder out = new StringBuilder();
        line(out, header, width);
        for (String[] row : rows) {
            line(out, row, width);
        }
        out.append("(").append(rows.size()).append(" rows)\n");
        System.out.println(out);
    }

    private static void line(StringBuilder out, String[] cells, int[] width) {
        for (int i = 0; i < cells.length; i++) {
            out.append(String.format("%-" + width[i] + "s", cells[i])).append(i < cells.length - 1 ? " | " : "\n");
        }
    }
}
