package io.outageexplorer.connector;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.outageexplorer.connector.IngestMessages.ExtractRequest;
import io.outageexplorer.connector.RunReport.RouteReport;
import io.outageexplorer.connector.RunReport.Status;
import io.outageexplorer.connector.RunTracker.RouteTally;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates one extraction run as a small pipeline over two Kafka topics.
 *
 * <pre>
 *   Connector ──publishes──▶ extract.requests ──▶ N ExtractWorkers (call EIA, validate)
 *                                                        │
 *   Connector ◀─RunTracker─ ResultLoader ◀── extract.results ◀┘   (one writer, upsert into Parquet)
 * </pre>
 *
 * <p>The run is cut into windows of one calendar year per route. The connector publishes one
 * request per window and waits; workers fetch windows in parallel; the loader stores each
 * window as soon as it is complete. The three routes are in flight together.
 *
 * <p>Failure policy (documented in the README):
 * <ul>
 *   <li>Kafka unreachable: the run fails before anything is requested from EIA;</li>
 *   <li>bad credentials abort the run at once: every other window would fail the same way;</li>
 *   <li>any other failure fails that window only. Windows that completed are stored; the route
 *       is reported as failed and says how many of its windows made it;</li>
 *   <li>bad rows are quarantined, and if they exceed {@code maxRejectRatio} of a window's extract
 *       the window is not stored, because that much bad data means the source or our
 *       understanding of it has changed.</li>
 * </ul>
 *
 * <p>A run lives in this process: if the process dies, the run is gone and its leftover
 * messages are ignored by the next one (they carry the old run id). Running again is always
 * safe, because storing is an upsert.
 */
public class Connector {

    public enum Mode {
        /** Re-read the whole history. */
        FULL,
        /** Read from (latest stored period - lookback); falls back to FULL for a route with no data. */
        INCREMENTAL
    }

    private static final Logger log = LoggerFactory.getLogger(Connector.class);
    private static final DateTimeFormatter RUN_ID =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final ConnectorConfig config;
    private final EiaClient client;
    private final ParquetStore store;
    private final Clock clock;
    private final IngestKafka kafka;

    public Connector(ConnectorConfig config) {
        this(config, new EiaClient(config), new ParquetStore(config.dataDir()), Clock.systemUTC());
    }

    Connector(ConnectorConfig config, EiaClient client, ParquetStore store, Clock clock) {
        this.config = config;
        this.client = client;
        this.store = store;
        this.clock = clock;
        this.kafka = new IngestKafka(config);
    }

    public RunReport run(Mode mode) {
        return run(mode, null, null);
    }

    /**
     * @param from overrides the first period to extract (null = decided by {@code mode})
     * @param to overrides the last period to extract (null = the route's latest available period)
     */
    public RunReport run(Mode mode, LocalDate from, LocalDate to) {
        Path meta = config.dataDir().resolve("_meta");
        try {
            Files.createDirectories(meta);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // Two runs merging into the same files at once could each overwrite the other's result.
        try (FileChannel channel = FileChannel.open(meta.resolve("run.lock"), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE);
                FileLock lock = channel.tryLock()) {
            if (lock == null) {
                throw new AlreadyRunningException();
            }
            return runLocked(mode, from, to, meta);
        } catch (java.nio.channels.OverlappingFileLockException e) {
            throw new AlreadyRunningException();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private RunReport runLocked(Mode mode, LocalDate from, LocalDate to, Path meta) {
        Instant startedAt = clock.instant();
        String runId = RUN_ID.format(startedAt) + "-" + UUID.randomUUID().toString().substring(0, 8);
        log.info("Run {} started (mode {}, from {}, to {}, {})", runId, mode, from, to, config);

        // Fails fast, before any call to EIA, if the broker is not there.
        kafka.ensureTopics();

        RunTracker tracker = new RunTracker(runId);
        Map<Route, LocalDate[]> ranges = new EnumMap<>(Route.class);
        Map<Route, String> planErrors = new EnumMap<>(Route.class);
        Map<Route, Long> rowsBefore = new EnumMap<>(Route.class);
        List<ExtractRequest> requests = new ArrayList<>();

        // 1. Plan: one cheap metadata call per route decides its range and checks its schema.
        String abortReason = null;
        for (Route route : Route.values()) {
            rowsBefore.put(route, store.count(route));
            if (abortReason != null) {
                planErrors.put(route, "skipped: " + abortReason);
                continue;
            }
            try {
                LocalDate[] range = plan(route, mode, from, to);
                ranges.put(route, range);
                for (LocalDate[] window : windows(range[0], range[1])) {
                    tracker.expect(route, window[0]);
                    requests.add(new ExtractRequest(runId, route, window[0], window[1]));
                }
            } catch (EiaException.Auth e) {
                abortReason = e.getMessage();
                planErrors.put(route, e.getMessage());
                log.error("{}: {} - aborting run, no route can succeed without valid credentials",
                        route.datasetName(), e.getMessage());
            } catch (RuntimeException e) {
                planErrors.put(route, e.getMessage());
                log.error("{}: failed before extraction: {}", route.datasetName(), e.getMessage());
            }
        }

        // 2. Execute: publish the requests, let the workers and the loader drain them, wait.
        boolean timedOut = false;
        if (abortReason == null && !requests.isEmpty()) {
            timedOut = !execute(tracker, requests, startedAt);
            abortReason = tracker.abortReason();
        }

        // 3. Report.
        List<RouteReport> reports = new ArrayList<>();
        for (Route route : Route.values()) {
            reports.add(report(route, tracker.tally(route), ranges.get(route), planErrors.get(route),
                    rowsBefore.get(route), abortReason, timedOut));
        }
        long ok = reports.stream().filter(RouteReport::ok).count();
        Status status = ok == reports.size() ? Status.SUCCESS : ok == 0 ? Status.FAILED : Status.PARTIAL;
        RunReport report = new RunReport(runId, mode.name(), startedAt, clock.instant(), status, reports);
        appendRunLog(meta.resolve("runs.jsonl"), report);
        log.info("Run {} finished: {}", runId, status);
        return report;
    }

    /** Reads the route's metadata, checks the schema, and returns {start, end} of what to extract. */
    private LocalDate[] plan(Route route, Mode mode, LocalDate from, LocalDate to) {
        EiaClient.RouteMetadata metadata = client.fetchMetadata(route);
        // Schema drift check: if EIA renames or drops what we depend on, stop before reading 700k rows.
        List<String> missing = new ArrayList<>();
        for (String column : List.of("capacity", "outage", "percentOutage")) {
            if (!metadata.dataColumns().contains(column)) {
                missing.add("data column " + column);
            }
        }
        if (route.hasFacility() && !metadata.facets().contains("facility")) {
            missing.add("facet facility");
        }
        if (route.hasGenerator() && !metadata.facets().contains("generator")) {
            missing.add("facet generator");
        }
        if (!missing.isEmpty()) {
            throw new BadDataException("route metadata no longer lists " + missing + "; the schema changed");
        }

        LocalDate stored = store.maxPeriod(route);
        LocalDate start = from != null ? from
                : mode == Mode.INCREMENTAL && stored != null ? stored.minusDays(config.lookbackDays())
                : metadata.startPeriod();
        if (start.isBefore(metadata.startPeriod())) {
            start = metadata.startPeriod();
        }
        LocalDate end = to != null ? to : metadata.endPeriod();
        log.info("{}: extracting {}..{} (available {}..{})", route.datasetName(), start, end,
                metadata.startPeriod(), metadata.endPeriod());
        return new LocalDate[] {start, end};
    }

    /** Calendar-year windows covering start..end. A year is the unit of work and of storage (one partition). */
    static List<LocalDate[]> windows(LocalDate start, LocalDate end) {
        List<LocalDate[]> windows = new ArrayList<>();
        for (LocalDate windowStart = start; !windowStart.isAfter(end);
                windowStart = LocalDate.of(windowStart.getYear() + 1, 1, 1)) {
            LocalDate yearEnd = LocalDate.of(windowStart.getYear(), 12, 31);
            windows.add(new LocalDate[] {windowStart, yearEnd.isAfter(end) ? end : yearEnd});
        }
        return windows;
    }

    /** @return false if the run timed out with windows still pending */
    private boolean execute(RunTracker tracker, List<ExtractRequest> requests, Instant ingestedAt) {
        int workerCount = Math.min(config.parallelism(), Math.min(requests.size(), IngestKafka.PARTITIONS));
        List<ExtractWorker> workers = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        ResultLoader loader = new ResultLoader(kafka, config, store, tracker, ingestedAt);
        try (KafkaProducer<String, String> producer = kafka.producer()) {
            threads.add(start(loader, "ingest-loader"));
            for (int i = 0; i < workerCount; i++) {
                ExtractWorker worker = new ExtractWorker(kafka, client, producer, tracker);
                workers.add(worker);
                threads.add(start(worker, "ingest-extract-" + i));
            }

            // Publish only once every worker has partitions (give up waiting after a while: a
            // worker that never gets any just leaves more work for the others).
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
            for (ExtractWorker worker : workers) {
                worker.awaitAssignment(java.time.Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
            }

            for (ExtractRequest request : requests) {
                // Round-robin over partitions rather than hashing the key: with only a few dozen
                // windows, hashing can leave some workers idle and others with a queue.
                int partition = requests.indexOf(request) % IngestKafka.PARTITIONS;
                String key = IngestMessages.windowKey(request.runId(), request.route(), request.start());
                producer.send(new ProducerRecord<>(kafka.requestsTopic(), partition, key,
                        IngestMessages.JSON.writeValueAsString(request))).get();
            }
            log.info("Run {}: {} windows requested, {} workers", tracker.runId(), requests.size(), workerCount);

            boolean finished = tracker.await(config.runTimeout());
            if (!finished) {
                log.error("Run {} timed out after {} with {} windows pending", tracker.runId(), config.runTimeout(),
                        tracker.pending().size());
            }
            return finished;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize an extract request", e);
        } catch (ExecutionException e) {
            throw new IngestKafka.KafkaUnavailableException(config.kafkaBootstrapServers(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            tracker.abort("interrupted");
            return false;
        } finally {
            workers.forEach(ExtractWorker::stop);
            loader.stop();
            for (Thread thread : threads) {
                try {
                    thread.join(30_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static Thread start(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private RouteReport report(Route route, RouteTally tally, LocalDate[] range, String planError, long rowsBefore,
            String abortReason, boolean timedOut) {
        String error = planError;
        if (error == null && tally.firstError != null) {
            error = tally.firstError + " (" + tally.windowsStored + " of " + tally.windows + " windows stored)";
        }
        if (error == null && tally.windowsStored < tally.windows) {
            error = (abortReason != null ? "aborted: " + abortReason : timedOut ? "timed out" : "incomplete") + " ("
                    + tally.windowsStored + " of " + tally.windows + " windows stored)";
        }
        return new RouteReport(route.datasetName(), error == null, error, range == null ? null : range[0],
                range == null ? null : range[1], tally.fetched, tally.reportedTotal, tally.valid, tally.rejected,
                tally.rejectReasons, tally.duplicateKeys, tally.outageAboveCapacity, tally.missingPercent, rowsBefore,
                tally.inserted, tally.updated, rowsBefore + tally.inserted, store.maxPeriod(route));
    }

    private static void appendRunLog(Path file, RunReport report) {
        try {
            Files.writeString(file, IngestMessages.JSON.writeValueAsString(report) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static class BadDataException extends RuntimeException {
        public BadDataException(String message) {
            super(message);
        }
    }

    public static class AlreadyRunningException extends RuntimeException {
        public AlreadyRunningException() {
            super("Another extraction run holds the lock on this data directory");
        }
    }
}
