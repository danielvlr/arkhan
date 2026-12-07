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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates one extraction run: for each route fetch, validate, merge, report.
 *
 * <p>Failure policy (documented in the README):
 * <ul>
 *   <li>bad credentials abort the run at once: every other route would fail the same way;</li>
 *   <li>any other failure fails that route only; its stored file is left as it was;</li>
 *   <li>bad rows are quarantined, and if they exceed {@code maxRejectRatio} of a route's extract
 *       the route fails without storing anything, because that much bad data means the source or
 *       our understanding of it has changed.</li>
 * </ul>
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
            return runLocked(mode, meta);
        } catch (java.nio.channels.OverlappingFileLockException e) {
            throw new AlreadyRunningException();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private RunReport runLocked(Mode mode, Path meta) {
        Instant startedAt = clock.instant();
        String runId = RUN_ID.format(startedAt) + "-" + UUID.randomUUID().toString().substring(0, 8);
        log.info("Run {} started (mode {}, {})", runId, mode, config);

        List<RouteReport> reports = new ArrayList<>();
        String abortReason = null;
        for (Route route : Route.values()) {
            LocalDate stored = store.maxPeriod(route);
            LocalDate start = mode == Mode.INCREMENTAL && stored != null
                    ? stored.minusDays(config.lookbackDays())
                    : null;
            if (abortReason != null) {
                reports.add(RouteReport.failed(route, start, "skipped: " + abortReason, store.count(route), stored));
                continue;
            }
            try {
                reports.add(load(route, start, runId, startedAt));
            } catch (EiaException.Auth e) {
                abortReason = e.getMessage();
                log.error("{}: {} - aborting run, no route can succeed without valid credentials",
                        route.datasetName(), e.getMessage());
                reports.add(RouteReport.failed(route, start, e.getMessage(), store.count(route), stored));
            } catch (RuntimeException e) {
                log.error("{}: failed, stored data left untouched: {}", route.datasetName(), e.getMessage());
                reports.add(RouteReport.failed(route, start, e.getMessage(), store.count(route), stored));
            }
        }

        long ok = reports.stream().filter(RouteReport::ok).count();
        Status status = ok == reports.size() ? Status.SUCCESS : ok == 0 ? Status.FAILED : Status.PARTIAL;
        RunReport report = new RunReport(runId, mode.name(), startedAt, clock.instant(), status, reports);
        appendRunLog(meta.resolve("runs.jsonl"), report);
        log.info("Run {} finished: {}", runId, status);
        return report;
    }

    private RouteReport load(Route route, LocalDate start, String runId, Instant ingestedAt) {
        log.info("{}: extracting from {}", route.datasetName(), start == null ? "the beginning" : start);

        // Keyed map: if EIA returns the same key twice in one extract, the last occurrence wins.
        Map<List<Object>, OutageRow> byKey = new LinkedHashMap<>();
        Map<String, Long> rejectReasons = new TreeMap<>();
        List<ObjectNode> rejected = new ArrayList<>();
        long[] duplicates = {0};
        // Each page is reduced to typed rows as it arrives; the raw JSON is not kept.
        long fetched = client.fetchAll(route, start, page -> {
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
        long duplicateKeys = duplicates[0];
        List<OutageRow> rows = new ArrayList<>(byKey.values());

        if (!rejected.isEmpty()) {
            Path quarantine = config.dataDir().resolve("rejected").resolve(route.datasetName())
                    .resolve(runId + ".jsonl");
            writeLines(quarantine, rejected);
            log.warn("{}: {} rows rejected {} -> {}", route.datasetName(), rejected.size(), rejectReasons,
                    quarantine);
        }
        double rejectRatio = fetched == 0 ? 0 : (double) rejected.size() / fetched;
        if (rejectRatio > config.maxRejectRatio()) {
            throw new BadDataException(String.format(
                    "%d of %d rows rejected (%.1f%%, limit %.1f%%) %s; nothing was stored for this route",
                    rejected.size(), fetched, rejectRatio * 100, config.maxRejectRatio() * 100, rejectReasons));
        }

        long outageAboveCapacity = rows.stream().filter(r -> r.outageMw() > r.capacityMw()).count();
        long missingPercent = rows.stream().filter(r -> r.percentOutage() == null).count();

        MergeResult merge = store.merge(route, rows, runId, ingestedAt);
        LocalDate watermark = store.maxPeriod(route);
        log.info("{}: fetched={} valid={} rejected={} duplicateKeys={} inserted={} updated={} stored={} watermark={}",
                route.datasetName(), fetched, rows.size(), rejected.size(), duplicateKeys, merge.inserted(),
                merge.updated(), merge.rowsAfter(), watermark);
        return new RouteReport(route.datasetName(), true, null, start, fetched, rows.size(), rejected.size(),
                rejectReasons, duplicateKeys, outageAboveCapacity, missingPercent, merge.rowsBefore(),
                merge.inserted(), merge.updated(), merge.rowsAfter(), watermark);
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

    public static class AlreadyRunningException extends RuntimeException {
        public AlreadyRunningException() {
            super("Another extraction run holds the lock on this data directory");
        }
    }
}
