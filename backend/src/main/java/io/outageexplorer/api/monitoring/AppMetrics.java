package io.outageexplorer.api.monitoring;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * Every metric the application publishes about itself, in one class, so the names used by the
 * alert rules and the dashboard (monitoring/) can be checked against one file.
 *
 * <p>Three questions they answer: is the data fresh and sound (gauges set after each load), is
 * the refresh working (counters and gauges set by each run), and how is the API being used and
 * refused (counters by outcome). HTTP and JVM metrics come from Spring Boot for free.
 */
@Component
public class AppMetrics {

    private final MeterRegistry registry;

    // --- data: set whenever the query engine (re)loads the model
    private final AtomicLong latestPeriodEpochSeconds = new AtomicLong();
    private final AtomicLong loadedAtEpochSeconds = new AtomicLong();
    private final MultiGauge datasetRows;
    private final MultiGauge dqFindings;

    // --- refresh: set by each run
    private final AtomicLong refreshRunning = new AtomicLong();
    private final AtomicLong lastRefreshSucceeded = new AtomicLong(1); // nothing has failed yet
    private final AtomicLong lastRefreshSuccessEpochSeconds = new AtomicLong();
    private final AtomicLong lastRunRowsRejected = new AtomicLong();
    private final AtomicLong lastRunWindowsFailed = new AtomicLong();

    public AppMetrics(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("outage.data.latest.period.timestamp", latestPeriodEpochSeconds, AtomicLong::doubleValue)
                .description("Latest day present in the served data, as a Unix timestamp. 0 = no data loaded.")
                .baseUnit("seconds").register(registry);
        Gauge.builder("outage.data.loaded.timestamp", loadedAtEpochSeconds, AtomicLong::doubleValue)
                .description("When the query engine last loaded the model.").baseUnit("seconds").register(registry);
        datasetRows = MultiGauge.builder("outage.dataset.rows").description("Rows served per dataset.")
                .register(registry);
        dqFindings = MultiGauge.builder("outage.dq.findings")
                .description("Findings of the automated data-quality checks, by check and severity.")
                .register(registry);

        Gauge.builder("outage.refresh.running", refreshRunning, AtomicLong::doubleValue)
                .description("1 while a refresh is running.").register(registry);
        Gauge.builder("outage.refresh.last.succeeded", lastRefreshSucceeded, AtomicLong::doubleValue)
                .description("1 if the most recent refresh loaded every route, 0 if it failed or was partial.")
                .register(registry);
        Gauge.builder("outage.refresh.last.success.timestamp", lastRefreshSuccessEpochSeconds, AtomicLong::doubleValue)
                .description("When a refresh last succeeded in this process. 0 = not since start.")
                .baseUnit("seconds").register(registry);
        Gauge.builder("outage.refresh.last.rows.rejected", lastRunRowsRejected, AtomicLong::doubleValue)
                .description("Rows rejected by validation in the most recent refresh.").register(registry);
        Gauge.builder("outage.refresh.last.routes.failed", lastRunWindowsFailed, AtomicLong::doubleValue)
                .description("Routes that failed in the most recent refresh.").register(registry);
    }

    // ---- data

    public void dataLoaded(long latestPeriodEpochSeconds, long loadedAtEpochSeconds, Map<String, Long> rowsByDataset,
            List<DqCount> findings) {
        this.latestPeriodEpochSeconds.set(latestPeriodEpochSeconds);
        this.loadedAtEpochSeconds.set(loadedAtEpochSeconds);
        datasetRows.register(rowsByDataset.entrySet().stream()
                .map(e -> MultiGauge.Row.of(Tags.of("dataset", e.getKey()), e.getValue())).toList(), true);
        dqFindings.register(findings.stream()
                .map(f -> MultiGauge.Row.of(Tags.of("check", f.check(), "severity", f.severity()), f.count()))
                .toList(), true);
    }

    public record DqCount(String check, String severity, long count) {}

    // ---- refresh

    public void refreshStarted() {
        refreshRunning.set(1);
    }

    /** @param status SUCCEEDED, PARTIAL or FAILED */
    public void refreshFinished(String status, Duration duration, long rowsRejected, long routesFailed,
            long finishedAtEpochSeconds) {
        refreshRunning.set(0);
        boolean succeeded = status.equals("SUCCEEDED");
        lastRefreshSucceeded.set(succeeded ? 1 : 0);
        if (succeeded) {
            lastRefreshSuccessEpochSeconds.set(finishedAtEpochSeconds);
        }
        lastRunRowsRejected.set(rowsRejected);
        lastRunWindowsFailed.set(routesFailed);
        Counter.builder("outage.refresh.runs").description("Refresh runs, by final status.")
                .tag("status", status).register(registry).increment();
        Timer.builder("outage.refresh.duration").description("How long a refresh took.").tag("status", status)
                .register(registry).record(duration);
    }

    // ---- API use

    /** @param outcome ok, invalid, forbidden, timeout, failed */
    public void query(String role, String outcome, Duration duration) {
        Timer.builder("outage.query.duration").description("SQL requests, by role and outcome.")
                .tag("role", role).tag("outcome", outcome).register(registry).record(duration);
    }

    /** @param capability dataset or refresh */
    public void accessDenied(String role, String capability) {
        Counter.builder("outage.access.denied").description("Requests refused by the access policy.")
                .tag("role", role).tag("capability", capability).register(registry).increment();
    }

    /** @param outcome success or failure */
    public void login(String outcome) {
        Counter.builder("outage.logins").description("Login attempts, by outcome.").tag("outcome", outcome)
                .register(registry).increment();
    }
}
