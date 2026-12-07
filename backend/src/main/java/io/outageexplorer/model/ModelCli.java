package io.outageexplorer.model;

import io.outageexplorer.connector.ConnectorConfig;
import io.outageexplorer.connector.DotEnv;
import java.nio.file.Path;
import java.util.Map;

/** Rebuilds the model from the stored raw data: {@code ModelCli}. Exit code 0 on success, 1 on failure. */
public final class ModelCli {

    private ModelCli() {}

    public static void main(String[] args) {
        Map<String, String> env = DotEnv.load(Path.of(""), System.getenv());
        Path dataDir = ConnectorConfig.dataDir(env);
        try {
            ModelBuilder.ModelReport report = new ModelBuilder(dataDir).build();
            report.rows().forEach((dataset, n) -> System.out.printf("  %-28s %,d rows%n", dataset, n));
            System.out.println("  data-quality findings: " + report.issuesByCheck());
        } catch (ModelBuilder.ModelException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }
}
