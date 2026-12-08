package io.outageexplorer.connector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.outageexplorer.connector.IngestMessages.ExtractRequest;
import io.outageexplorer.connector.IngestMessages.ExtractResult;
import io.outageexplorer.connector.IngestMessages.ResultType;
import io.outageexplorer.connector.IngestMessages.WindowStats;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Consumes extract requests and does the slow part: calling EIA.
 *
 * <p>Several workers run at once, each with its own consumer in the same consumer group. Kafka
 * hands each of them a share of the request topic's partitions, so windows are fetched in
 * parallel without the workers knowing about each other. For every request a worker publishes
 * the validated rows in batches and then one DONE (or one FAILED) to the results topic.
 *
 * <p>A worker never touches the Parquet files. Fetching is parallel; storing has one writer
 * ({@link ResultLoader}).
 */
final class ExtractWorker implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(ExtractWorker.class);

    private final IngestKafka kafka;
    private final EiaClient client;
    private final KafkaProducer<String, String> producer;
    private final RunTracker tracker;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final CountDownLatch assigned = new CountDownLatch(1);
    private volatile KafkaConsumer<String, String> consumer;

    ExtractWorker(IngestKafka kafka, EiaClient client, KafkaProducer<String, String> producer, RunTracker tracker) {
        this.kafka = kafka;
        this.client = client;
        this.producer = producer;
        this.tracker = tracker;
    }

    @Override
    public void run() {
        // One window can take minutes when EIA is slow and requests are retried with backoff;
        // the poll interval must outlast that or Kafka would hand the window to another worker.
        try (KafkaConsumer<String, String> c = kafka.consumer("extractors", Duration.ofMinutes(15), 1)) {
            consumer = c;
            c.subscribe(List.of(kafka.requestsTopic()), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                    if (!partitions.isEmpty()) {
                        assigned.countDown();
                    }
                }

                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                    // nothing to hand over: a window is committed only after its results are published
                }
            });
            while (!stopped.get()) {
                for (ConsumerRecord<String, String> record : c.poll(Duration.ofMillis(300))) {
                    handle(record.value());
                }
                // Commit only after the results of the window are on the results topic. If this
                // process dies first, the request is delivered again and the window is re-read.
                commit(c);
            }
        } catch (WakeupException e) {
            // stop() was called while polling: the normal way out
        } catch (RuntimeException e) {
            if (!stopped.get()) {
                log.error("Extract worker stopped unexpectedly", e);
                tracker.abort("extract worker failed: " + e.getMessage());
            }
        }
    }

    /**
     * Waits until Kafka has given this worker partitions to read. The connector publishes the
     * requests only after every worker is ready, so the first worker to join does not start a
     * slow EIA call while holding all the partitions the others are waiting for.
     */
    boolean awaitAssignment(Duration timeout) throws InterruptedException {
        return assigned.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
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

    private void handle(String json) {
        ExtractRequest request;
        try {
            request = IngestMessages.JSON.readValue(json, ExtractRequest.class);
        } catch (JsonProcessingException e) {
            log.warn("Skipping an unreadable extract request: {}", e.getOriginalMessage());
            return;
        }
        // Requests left behind by a run that died, or already settled (redelivery), are not ours to do.
        if (!request.runId().equals(tracker.runId()) || tracker.aborted()
                || !tracker.isPending(request.route(), request.start())) {
            return;
        }
        String key = IngestMessages.windowKey(request.runId(), request.route(), request.start());
        try {
            extract(request, key);
        } catch (EiaException.Auth e) {
            publish(key, failure(request, e.getMessage(), true));
        } catch (RuntimeException e) {
            publish(key, failure(request, e.getMessage(), false));
        }
    }

    private void extract(ExtractRequest request, String key) {
        Route route = request.route();
        // Keyed map: if EIA returns the same key twice in one extract, the last occurrence wins.
        Map<List<Object>, OutageRow> byKey = new LinkedHashMap<>();
        Map<String, Long> rejectReasons = new TreeMap<>();
        List<JsonNode> rejected = new ArrayList<>();
        long[] duplicates = {0};
        // Each page is reduced to typed rows as it arrives; the raw JSON is not kept.
        EiaClient.Fetched fetched = client.fetchAll(route, request.start(), request.end(), page -> {
            for (JsonNode node : page) {
                RowValidator.Result result = RowValidator.validate(route, node);
                if (!result.valid()) {
                    rejectReasons.merge(result.rejectReason(), 1L, Long::sum);
                    rejected.add(IngestMessages.JSON.createObjectNode().put("reason", result.rejectReason())
                            .set("row", node));
                    continue;
                }
                OutageRow row = result.row();
                List<Object> rowKey = new ArrayList<>();
                rowKey.add(row.period());
                rowKey.add(row.facilityId());
                rowKey.add(row.generatorId());
                if (byKey.put(rowKey, row) != null) {
                    duplicates[0]++;
                }
            }
        });

        List<OutageRow> rows = new ArrayList<>(byKey.values());
        for (int from = 0; from < rows.size(); from += IngestMessages.BATCH_ROWS) {
            List<OutageRow> batch = rows.subList(from, Math.min(from + IngestMessages.BATCH_ROWS, rows.size()));
            publish(key, new ExtractResult(ResultType.BATCH, request.runId(), route, request.start(), request.end(),
                    new ArrayList<>(batch), null, null, null));
        }
        // DONE states how many rows the batches must add up to, so the loader can tell a complete
        // window from one whose batches were lost.
        publish(key, new ExtractResult(ResultType.DONE, request.runId(), route, request.start(), request.end(), null,
                new WindowStats(fetched.rows(), fetched.reportedTotal(), rows.size(), duplicates[0], rejectReasons,
                        rejected), null, null));
        log.info("{}: {}..{} extracted {} rows ({} rejected)", route.datasetName(), request.start(), request.end(),
                rows.size(), rejected.size());
    }

    private static ExtractResult failure(ExtractRequest request, String error, boolean auth) {
        return new ExtractResult(ResultType.FAILED, request.runId(), request.route(), request.start(), request.end(),
                null, null, error, auth);
    }

    /** Sends and waits for the broker's acknowledgement: a result is either on the topic or the window fails. */
    private void publish(String key, ExtractResult result) {
        try {
            producer.send(new ProducerRecord<>(kafka.resultsTopic(), key, IngestMessages.JSON.writeValueAsString(result)))
                    .get();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize an extract result", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing an extract result", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Could not publish to " + kafka.resultsTopic() + ": "
                    + e.getCause().getMessage(), e.getCause());
        }
    }
}
