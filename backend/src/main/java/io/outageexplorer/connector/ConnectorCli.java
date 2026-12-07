package io.outageexplorer.connector;

import io.outageexplorer.connector.RunReport.RouteReport;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;

/**
 * Command-line entry point: {@code ConnectorCli [--full] [--from YYYY-MM-DD] [--to YYYY-MM-DD]}.
 * Exit codes: 0 success, 1 failed, 2 partial, 3 configuration error, 4 already running.
 */
public final class ConnectorCli {

    private ConnectorCli() {}

    public static void main(String[] args) {
        System.exit(run(args));
    }

    private static LocalDate dateArg(String[] args, String name) {
        int i = Arrays.asList(args).indexOf(name);
        return i >= 0 && i + 1 < args.length ? LocalDate.parse(args[i + 1]) : null;
    }

    static int run(String[] args) {
        Connector.Mode mode = Arrays.asList(args).contains("--full") ? Connector.Mode.FULL
                : Connector.Mode.INCREMENTAL;
        RunReport report;
        try {
            LocalDate from = dateArg(args, "--from");
            LocalDate to = dateArg(args, "--to");
            ConnectorConfig config = ConnectorConfig.fromEnv(DotEnv.load(Path.of(""), System.getenv()));
            report = new Connector(config).run(mode, from, to);
        } catch (DateTimeParseException e) {
            System.err.println("Configuration error: --from / --to must be YYYY-MM-DD");
            return 3;
        } catch (ConnectorConfig.ConfigException e) {
            System.err.println("Configuration error: " + e.getMessage());
            return 3;
        } catch (Connector.AlreadyRunningException e) {
            System.err.println(e.getMessage());
            return 4;
        }
        System.out.printf("%nRun %s: %s%n", report.runId(), report.status());
        for (RouteReport r : report.routes()) {
            if (r.ok()) {
                System.out.printf("  %-9s OK      fetched=%d (api total %d) rejected=%d inserted=%d updated=%d stored=%d watermark=%s%n",
                        r.dataset(), r.fetched(), r.reportedTotal(), r.rejected(), r.inserted(), r.updated(), r.rowsAfter(),
                        r.watermark());
            } else {
                System.out.printf("  %-9s FAILED  %s%n", r.dataset(), r.error());
            }
        }
        return switch (report.status()) {
            case SUCCESS -> 0;
            case FAILED -> 1;
            case PARTIAL -> 2;
        };
    }
}
