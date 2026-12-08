package io.outageexplorer.api.refresh;

import io.outageexplorer.api.error.ApiException;
import io.outageexplorer.api.monitoring.AppMetrics;
import io.outageexplorer.api.query.QueryEngine;
import io.outageexplorer.api.security.AccessPolicy;
import io.outageexplorer.api.security.AppUser;
import io.outageexplorer.connector.Connector;
import io.outageexplorer.connector.RunReport;
import io.outageexplorer.model.ModelBuilder;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * The refresh capability: load from EIA, rebuild the model, reload the query engine.
 *
 * <p>Asynchronous. A refresh takes from a few seconds (daily increment) to minutes (full
 * history) and depends on a third party, so the request returns a job id at once and the
 * caller polls for the outcome. One refresh runs at a time; a second request while one is
 * running is refused rather than queued, because it would only repeat the same work.
 *
 * <p>Jobs live in memory: the last few are kept for display and are lost on restart. The
 * durable record of what each load did is {@code data/_meta/runs.jsonl}.
 */
@Service
public class RefreshService {

    public enum JobStatus {
        RUNNING,
        /** Everything loaded and the model was rebuilt. */
        SUCCEEDED,
        /** Some routes loaded; the model was rebuilt from what is stored. */
        PARTIAL,
        /** Nothing changed: the data being served is what it was before. */
        FAILED
    }

    public record Job(String id, JobStatus status, String mode, String requestedBy, Instant startedAt,
            Instant finishedAt, String message, RunReport load, ModelBuilder.ModelReport model) {}

    private static final Logger log = LoggerFactory.getLogger(RefreshService.class);
    private static final int KEPT_JOBS = 20;

    private final AccessPolicy policy;
    private final RefreshRunner runner;
    private final QueryEngine engine;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "refresh");
        thread.setDaemon(true);
        return thread;
    });
    private final Deque<Job> jobs = new ArrayDeque<>();
    private final AppMetrics metrics;

    public RefreshService(AccessPolicy policy, RefreshRunner runner, QueryEngine engine, AppMetrics metrics) {
        this.metrics = metrics;
        this.policy = policy;
        this.runner = runner;
        this.engine = engine;
    }

    public synchronized Job start(AppUser user, Connector.Mode mode) {
        policy.requireRefresh(user);
        if (!jobs.isEmpty() && jobs.peekFirst().status() == JobStatus.RUNNING) {
            throw new ApiException(HttpStatus.CONFLICT, "REFRESH_IN_PROGRESS",
                    "A refresh is already running (job " + jobs.peekFirst().id() + ")");
        }
        Job job = new Job(UUID.randomUUID().toString(), JobStatus.RUNNING, mode.name(), user.username(),
                Instant.now(), null, null, null, null);
        jobs.addFirst(job);
        while (jobs.size() > KEPT_JOBS) {
            jobs.removeLast();
        }
        log.info("REFRESH started job={} mode={} by={}", job.id(), mode, user.username());
        metrics.refreshStarted();
        executor.submit(() -> execute(job, mode));
        return job;
    }

    public synchronized Job get(AppUser user, String id) {
        policy.requireRefresh(user);
        return jobs.stream().filter(job -> job.id().equals(id)).findFirst()
                .orElseThrow(() -> ApiException.notFound("JOB_NOT_FOUND", "No refresh job with id '" + id + "'"));
    }

    /** The most recent job, for the service's own status reporting (no user involved). */
    public synchronized java.util.Optional<Job> latest() {
        return java.util.Optional.ofNullable(jobs.peekFirst());
    }

    public synchronized List<Job> recent(AppUser user) {
        policy.requireRefresh(user);
        return new ArrayList<>(jobs);
    }

    private void execute(Job job, Connector.Mode mode) {
        RunReport load = null;
        ModelBuilder.ModelReport model = null;
        JobStatus status;
        String message;
        try {
            load = runner.load(mode);
            if (load.status() == RunReport.Status.FAILED) {
                status = JobStatus.FAILED;
                message = "Nothing was loaded: " + load.routes().get(0).error();
            } else {
                model = runner.buildModel();
                // Swap the served data only after both the load and the model build worked.
                engine.reload();
                status = load.status() == RunReport.Status.SUCCESS ? JobStatus.SUCCEEDED : JobStatus.PARTIAL;
                message = status == JobStatus.SUCCEEDED ? "Data refreshed"
                        : "Some routes failed; the model was rebuilt from what is stored";
            }
        } catch (RuntimeException e) {
            log.error("REFRESH job={} failed", job.id(), e);
            status = JobStatus.FAILED;
            message = e.getMessage();
        }
        log.info("REFRESH finished job={} status={}", job.id(), status);
        Instant finishedAt = Instant.now();
        long rejected = load == null ? 0 : load.routes().stream().mapToLong(RunReport.RouteReport::rejected).sum();
        long routesFailed = load == null ? 0 : load.routes().stream().filter(r -> !r.ok()).count();
        metrics.refreshFinished(status.name(), java.time.Duration.between(job.startedAt(), finishedAt), rejected,
                routesFailed, finishedAt.getEpochSecond());
        finish(new Job(job.id(), status, job.mode(), job.requestedBy(), job.startedAt(), Instant.now(), message,
                load, model));
    }

    private synchronized void finish(Job finished) {
        List<Job> copy = new ArrayList<>(jobs);
        jobs.clear();
        for (Job job : copy) {
            jobs.addLast(job.id().equals(finished.id()) ? finished : job);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
