package io.outageexplorer.connector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.outageexplorer.connector.IngestMessages.ExtractResult;
import io.outageexplorer.connector.IngestMessages.WindowStats;
import io.outageexplorer.connector.ParquetStore.MergeResult;
import io.outageexplorer.connector.RunTracker.RouteTally;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Consumes extract results and stores them: the single writer of the Parquet files.
 *
 * <p>Batches of a window are held in memory until its DONE arrives, then the window is merged
 * in one step. Two properties make redelivery harmless: rows are buffered by natural key, so a
 * batch received twice overwrites itself, and the merge is an upsert, so a window stored twice
 * changes nothing. Kafka delivers at least once; the sink is idempotent.
 */
final class ResultLoader implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(ResultLoader.class);

    private final IngestKafka kafka;
    private final ConnectorConfig config;
    private final ParquetStore store;
    private final RunTracker tracker;
    private final Instant ingestedAt;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final Map<String, Map<List<Object>, OutageRow>> buffers = new HashMap<>();
    private volatile KafkaConsumer<String, String> consumer;

    ResultLoader(IngestKafka kafka, ConnectorConfig config, ParquetStore store, RunTracker tracker,
            Instant ingestedAt) {
        this.kafka = kafka;
        this.config = config;
        this.store = store;
        this.tracker = tracker;
        this.ingestedAt = ingestedAt;
    }

    @Override
    public void run() {
        try (KafkaConsumer<String, String> c = kafka.consumer("loader", Duration.ofMinutes(5), 50)) {
            consumer = c;
            c.subscribe(List.of(kafka.resultsTopic()));
            while (!stopped.get()) {
                for (ConsumerRecord<String, String> record : c.poll(Duration.ofMillis(300))) {
                    handle(record.key(), record.value());
                }
                commit(c);
            }
        } catch (WakeupException e) {
            // stop() was called while polling: the normal way out
        } catch (RuntimeException e) {
            if (!stopped.get()) {
                log.error("Result loader stopped unexpectedly", e);
                tracker.abort("result loader failed: " + e.getMessage());
            }
        }
    }

    /**
     * Commits what has been processed. A commit can be refused while the group is rebalancing or
     * after this consumer lost its partitions; that is not an error here. The messages will be
     * delivered again, to this consumer or another, and handling one twice is harmless.
     */
    private static void commit(KafkaConsumer<String, String> c) {
        try {
            c.commitSync();
        } catch (RebalanceInProgressException | CommitFailedException e) {
            log.debug("Offset commit postponed: {}", e.getMessage());
        }
    }

    void stop() {
        stopped.set(true);
        KafkaConsumer<String, String> c = consumer;
        if (c != null) {
            c.wakeup();
        }
    }

    private void handle(String key, String json) {
        ExtractResult result;
        try {
            result = IngestMessages.JSON.readValue(json, ExtractResult.class);
        } catch (JsonProcessingException e) {
            log.warn("Skipping an unreadable extract result: {}", e.getOriginalMessage());
            return;
        }
        // Results of another run (one that died before this process started) or of a window that
        // is already settled are ignored.
        if (!result.runId().equals(tracker.runId()) || !tracker.isPending(result.route(), result.start())) {
            return;
        }
        switch (result.type()) {
            case BATCH -> {
                Map<List<Object>, OutageRow> buffer = buffers.computeIfAbsent(key, k -> new LinkedHashMap<>());
                for (OutageRow row : result.rows()) {
                    List<Object> rowKey = new ArrayList<>();
                    rowKey.add(row.period());
                    rowKey.add(row.facilityId());
                    rowKey.add(row.generatorId());
                    buffer.put(rowKey, row);
                }
            }
            case DONE -> {
                Map<List<Object>, OutageRow> buffer = buffers.remove(key);
                try {
                    storeWindow(result, buffer == null ? List.of() : new ArrayList<>(buffer.values()));
                    tracker.stored(result.route(), result.start());
                } catch (RuntimeException e) {
                    log.error("{}: window {}..{} not stored: {}", result.route().datasetName(), result.start(),
                            result.end(), e.getMessage());
                    tracker.failed(result.route(), result.start(), result.end(), e.getMessage());
                }
            }
            case FAILED -> {
                buffers.remove(key);
                log.error("{}: window {}..{} failed: {}", result.route().datasetName(), result.start(), result.end(),
                        result.error());
                tracker.failed(result.route(), result.start(), result.end(), result.error());
                if (Boolean.TRUE.equals(result.authFailure())) {
                    tracker.abort(result.error());
                }
            }
        }
    }

    private void storeWindow(ExtractResult done, List<OutageRow> rows) {
        Route route = done.route();
        WindowStats stats = done.stats();
        RouteTally tally = tracker.tally(route);
        if (rows.size() != stats.validRows()) {
            throw new Connector.BadDataException("received " + rows.size() + " rows but the extract announced "
                    + stats.validRows() + "; nothing was stored for this window");
        }
        tally.fetched += stats.fetched();
        tally.reportedTotal += stats.reportedTotal();
        tally.rejected += stats.rejectedRows().size();
        stats.rejectReasons().forEach((reason, n) -> tally.rejectReasons.merge(reason, n, Long::sum));
        if (!stats.rejectedRows().isEmpty()) {
            Path quarantine = config.dataDir().resolve("rejected").resolve(route.datasetName())
                    .resolve(done.runId() + "_" + done.start() + ".jsonl");
            writeLines(quarantine, stats.rejectedRows());
            log.warn("{}: {} rows rejected {} -> {}", route.datasetName(), stats.rejectedRows().size(),
                    stats.rejectReasons(), quarantine);
        }
        double rejectRatio = stats.fetched() == 0 ? 0 : (double) stats.rejectedRows().size() / stats.fetched();
        if (rejectRatio > config.maxRejectRatio()) {
            throw new Connector.BadDataException(String.format(
                    "%d of %d rows rejected (%.1f%%, limit %.1f%%) %s; nothing was stored for this window",
                    stats.rejectedRows().size(), stats.fetched(), rejectRatio * 100, config.maxRejectRatio() * 100,
                    stats.rejectReasons()));
        }

        MergeResult merge = store.merge(route, rows, done.runId(), ingestedAt);
        tally.valid += rows.size();
        tally.duplicateKeys += stats.duplicateKeys();
        tally.outageAboveCapacity += rows.stream().filter(r -> r.outageMw() > r.capacityMw()).count();
        tally.missingPercent += rows.stream().filter(r -> r.percentOutage() == null).count();
        tally.inserted += merge.inserted();
        tally.updated += merge.updated();
        log.info("{}: {}..{} stored: fetched={} valid={} rejected={} inserted={} updated={}", route.datasetName(),
                done.start(), done.end(), stats.fetched(), rows.size(), stats.rejectedRows().size(), merge.inserted(),
                merge.updated());
    }

    private static void writeLines(Path file, List<JsonNode> lines) {
        try {
            Files.createDirectories(file.getParent());
            try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                for (JsonNode line : lines) {
                    out.write(IngestMessages.JSON.writeValueAsString(line));
                    out.newLine();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
