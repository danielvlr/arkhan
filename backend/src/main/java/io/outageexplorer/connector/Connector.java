package io.outageexplorer.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.outageexplorer.connector.ParquetStore.MergeResult;
import io.outageexplorer.connector.RunReport.RouteReport;
import io.outageexplorer.connector.RunReport.Status;
import java.io.BufferedWriter;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates one extraction run: for each route fetch, validate, merge, report.
 *
 * <p>Failure policy (documented in the README):
 * <ul>
 *   <li>bad credentials abort the run at once: every other route would fail the same way;</li>
 *   <li>any other failure fails that route only, at the window where it happened;</li>
 *   <li>bad rows are quarantined, and if they exceed {@code maxRejectRatio} of a window's extract
 *       the window is not stored and the route fails, because that much bad data means the source
 *       or our understanding of it has changed.</li>
 * </ul>
 *
 * <p>A route is extracted in calendar-year windows, each merged as soon as it is validated. The
 * facility and generator routes are ~700k rows and take many minutes end to end; with windows a
 * failure late in the run keeps everything already merged, and the re-run only costs requests,
 * never duplicates (the merge is an upsert).
 */
public class Connector {

    public enum Mode {
        /** Re-read the whole history. */
        FULL,
        /** Read from (latest stored period - lookback); falls back to FULL for a route with no data. */
        INCREMENTAL
    }

    private static final Logger log = LoggerFactory.getLogger(Connector.class);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final DateTimeFormatter RUN_ID =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final ConnectorConfig config;
    private final EiaClient client;
    private final ParquetStore store;
    private final Clock clock;

    public Connector(ConnectorConfig config) {
        this(config, new EiaClient(config), new ParquetStore(config.dataDir()), Clock.systemUTC());
    }

    Connector(ConnectorConfig config, EiaClient client, ParquetStore store, Clock clock) {
        this.config = config;
        this.client = client;
        this.store = store;
        this.clock = clock;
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

        List<RouteReport> reports = new ArrayList<>();
        String abortReason = null;
        for (Route route : Route.values()) {
            if (abortReason != null) {
                reports.add(new RouteTally(route, store.count(route)).failed("skipped: " + abortReason,
                        store.maxPeriod(route)));
                continue;
            }
            RouteTally tally = new RouteTally(route, store.count(route));
            try {
                load(route, mode, from, to, runId, startedAt, tally);
                reports.add(tally.succeeded(store.maxPeriod(route)));
            } catch (EiaException.Auth e) {
                abortReason = e.getMessage();
                log.error("{}: {} - aborting run, no route can succeed without valid credentials",
                        route.datasetName(), e.getMessage());
                reports.add(tally.failed(e.getMessage(), store.maxPeriod(route)));
            } catch (RuntimeException e) {
                log.error("{}: failed: {}", route.datasetName(), e.getMessage());
                reports.add(tally.failed(e.getMessage(), store.maxPeriod(route)));
            }
        }

        long ok = reports.stream().filter(RouteReport::ok).count();
        Status status = ok == reports.size() ? Status.SUCCESS : ok == 0 ? Status.FAILED : Status.PARTIAL;
        RunReport report = new RunReport(runId, mode.name(), startedAt, clock.instant(), status, reports);
        appendRunLog(meta.resolve("runs.jsonl"), report);
        log.info("Run {} finished: {}", runId, status);
        return report;
    }

    private void load(Route route, Mode mode, LocalDate from, LocalDate to, String runId, Instant ingestedAt,
            RouteTally tally) {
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
        tally.requestedStart = start;
        tally.requestedEnd = end;
        log.info("{}: extracting {}..{} (available {}..{})", route.datasetName(), start, end,
                metadata.startPeriod(), metadata.endPeriod());

        List<LocalDate[]> windows = new ArrayList<>();
        for (LocalDate windowStart = start; !windowStart.isAfter(end);
                windowStart = LocalDate.of(windowStart.getYear() + 1, 1, 1)) {
            LocalDate yearEnd = LocalDate.of(windowStart.getYear(), 12, 31);
            windows.add(new LocalDate[] {windowStart, yearEnd.isAfter(end) ? end : yearEnd});
        }
        if (windows.isEmpty()) {
            return;
        }

        // Windows are fetched in parallel (the network is the slow part) but merged one at a time,
        // in order, on this thread: the Parquet file has a single writer and "earlier windows were
        // stored" stays true when a later one fails.
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(config.parallelism(), windows.size()));
        try {
            List<Future<WindowExtract>> futures = new ArrayList<>();
            for (LocalDate[] window : windows) {
                futures.add(pool.submit(() -> extractWindow(route, window[0], window[1])));
            }
            for (int i = 0; i < windows.size(); i++) {
                LocalDate[] window = windows.get(i);
                try {
                    storeWindow(route, futures.get(i).get(), runId, ingestedAt, tally);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new WindowFailedException("interrupted", e);
                } catch (ExecutionException | RuntimeException e) {
                    Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
                    if (cause instanceof EiaException.Auth auth) {
                        throw auth;
                    }
                    throw new WindowFailedException("window " + window[0] + ".." + window[1] + ": "
                            + cause.getMessage() + (tally.windowsStored > 0
                                    ? " (" + tally.windowsStored + " earlier windows were stored)" : ""), cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** One window's extract, reduced to typed rows. Built on a worker thread, consumed on the caller's. */
    private record WindowExtract(LocalDate start, LocalDate end, EiaClient.Fetched fetched, List<OutageRow> rows,
            List<ObjectNode> rejected, Map<String, Long> rejectReasons, long duplicateKeys) {}

    private WindowExtract extractWindow(Route route, LocalDate start, LocalDate end) {
        // Keyed map: if EIA returns the same key twice in one extract, the last occurrence wins.
        Map<List<Object>, OutageRow> byKey = new LinkedHashMap<>();
        Map<String, Long> rejectReasons = new TreeMap<>();
        List<ObjectNode> rejected = new ArrayList<>();
        long[] duplicates = {0};
        // Each page is reduced to typed rows as it arrives; the raw JSON is not kept.
        EiaClient.Fetched fetched = client.fetchAll(route, start, end, page -> {
            for (JsonNode node : page) {
                RowValidator.Result result = RowValidator.validate(route, node);
                if (!result.valid()) {
                    rejectReasons.merge(result.rejectReason(), 1L, Long::sum);
                    ObjectNode entry = JSON.createObjectNode();
                    entry.put("reason", result.rejectReason());
                    entry.set("row", node);
                    rejected.add(entry);
                    continue;
                }
                OutageRow row = result.row();
                List<Object> key = new ArrayList<>();
                key.add(row.period());
                key.add(row.facilityId());
                key.add(row.generatorId());
                if (byKey.put(key, row) != null) {
                    duplicates[0]++;
                }
            }
        });
        return new WindowExtract(start, end, fetched, new ArrayList<>(byKey.values()), rejected, rejectReasons,
                duplicates[0]);
    }

    private void storeWindow(Route route, WindowExtract extract, String runId, Instant ingestedAt,
            RouteTally tally) {
        EiaClient.Fetched fetched = extract.fetched();
        List<OutageRow> rows = extract.rows();
        List<ObjectNode> rejected = extract.rejected();
        Map<String, Long> rejectReasons = extract.rejectReasons();
        LocalDate start = extract.start();
        LocalDate end = extract.end();
        long duplicateKeys = extract.duplicateKeys();

        tally.fetched += fetched.rows();
        tally.reportedTotal += fetched.reportedTotal();
        tally.rejected += rejected.size();
        rejectReasons.forEach((reason, n) -> tally.rejectReasons.merge(reason, n, Long::sum));
        if (!rejected.isEmpty()) {
            Path quarantine = config.dataDir().resolve("rejected").resolve(route.datasetName())
                    .resolve(runId + "_" + start + ".jsonl");
            writeLines(quarantine, rejected);
            log.warn("{}: {} rows rejected {} -> {}", route.datasetName(), rejected.size(), rejectReasons,
                    quarantine);
        }
        double rejectRatio = fetched.rows() == 0 ? 0 : (double) rejected.size() / fetched.rows();
        if (rejectRatio > config.maxRejectRatio()) {
            throw new BadDataException(String.format(
                    "%d of %d rows rejected (%.1f%%, limit %.1f%%) %s; nothing was stored for this window",
                    rejected.size(), fetched.rows(), rejectRatio * 100, config.maxRejectRatio() * 100,
                    rejectReasons));
        }

        MergeResult merge = store.merge(route, rows, runId, ingestedAt);
        tally.valid += rows.size();
        tally.duplicateKeys += duplicateKeys;
        tally.outageAboveCapacity += rows.stream().filter(r -> r.outageMw() > r.capacityMw()).count();
        tally.missingPercent += rows.stream().filter(r -> r.percentOutage() == null).count();
        tally.inserted += merge.inserted();
        tally.updated += merge.updated();
        tally.windowsStored++;
        log.info("{}: {}..{} fetched={} valid={} rejected={} duplicateKeys={} inserted={} updated={} stored={}",
                route.datasetName(), start, end, fetched.rows(), rows.size(), rejected.size(), duplicateKeys,
                merge.inserted(), merge.updated(), tally.rowsBefore + tally.inserted);
    }

    /** Running totals for one route across its windows. */
    private static final class RouteTally {
        final Route route;
        final long rowsBefore;
        LocalDate requestedStart;
        LocalDate requestedEnd;
        long fetched;
        long reportedTotal;
        long valid;
        long rejected;
        final Map<String, Long> rejectReasons = new TreeMap<>();
        long duplicateKeys;
        long outageAboveCapacity;
        long missingPercent;
        long inserted;
        long updated;
        int windowsStored;

        RouteTally(Route route, long rowsBefore) {
            this.route = route;
            this.rowsBefore = rowsBefore;
        }

        RouteReport succeeded(LocalDate watermark) {
            return report(true, null, watermark);
        }

        RouteReport failed(String error, LocalDate watermark) {
            return report(false, error, watermark);
        }

        private RouteReport report(boolean ok, String error, LocalDate watermark) {
            return new RouteReport(route.datasetName(), ok, error, requestedStart, requestedEnd, fetched,
                    reportedTotal, valid, rejected, rejectReasons, duplicateKeys, outageAboveCapacity,
                    missingPercent, rowsBefore, inserted, updated, rowsBefore + inserted, watermark);
        }
    }

    private static void appendRunLog(Path file, RunReport report) {
        try {
            Files.writeString(file, JSON.writeValueAsString(report) + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeLines(Path file, List<ObjectNode> lines) {
        try {
            Files.createDirectories(file.getParent());
            try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                for (ObjectNode line : lines) {
                    out.write(JSON.writeValueAsString(line));
                    out.newLine();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static class BadDataException extends RuntimeException {
        public BadDataException(String message) {
            super(message);
        }
    }

    public static class WindowFailedException extends RuntimeException {
        public WindowFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class AlreadyRunningException extends RuntimeException {
        public AlreadyRunningException() {
            super("Another extraction run holds the lock on this data directory");
        }
    }
}
