package io.outageexplorer.connector;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/** Topic names and client settings for the ingestion pipeline, in one place. */
final class IngestKafka {

    /** Number of windows that can be in flight at once is bounded by this and by EIA_PARALLELISM. */
    static final int PARTITIONS = 8;

    private final ConnectorConfig config;

    IngestKafka(ConnectorConfig config) {
        this.config = config;
    }

    String requestsTopic() {
        return config.kafkaTopicPrefix() + ".extract.requests";
    }

    String resultsTopic() {
        return config.kafkaTopicPrefix() + ".extract.results";
    }

    /**
     * Creates the two topics if they do not exist. Also the connectivity check: if the broker
     * cannot be reached this fails within a few seconds with a message that says so, instead of
     * the run hanging on its first send.
     */
    void ensureTopics() {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, config.kafkaBootstrapServers());
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 3_000);
        props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 6_000);
        try (Admin admin = Admin.create(props)) {
            List<NewTopic> topics = List.of(new NewTopic(requestsTopic(), PARTITIONS, (short) 1),
                    new NewTopic(resultsTopic(), PARTITIONS, (short) 1));
            try {
                admin.createTopics(topics).all().get(8, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof TopicExistsException)) {
                    // One of the two may exist already; make sure both are there before going on.
                    admin.describeTopics(List.of(requestsTopic(), resultsTopic())).allTopicNames()
                            .get(8, TimeUnit.SECONDS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KafkaUnavailableException(config.kafkaBootstrapServers(), e);
        } catch (ExecutionException | TimeoutException | org.apache.kafka.common.KafkaException e) {
            throw new KafkaUnavailableException(config.kafkaBootstrapServers(), e);
        }
    }

    KafkaProducer<String, String> producer() {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, config.kafkaBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        // No message may be lost or reordered within a window: wait for the broker's
        // acknowledgement, and let the idempotent producer absorb its own retries.
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 60_000);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 20_000);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 20_000);
        return new KafkaProducer<>(props);
    }

    /**
     * @param group consumers in the same group share the partitions of a topic between them,
     *        which is what makes N extract workers process N windows in parallel
     * @param maxPollInterval how long one message may take before Kafka assumes the consumer died
     */
    KafkaConsumer<String, String> consumer(String group, Duration maxPollInterval, int maxPollRecords) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, config.kafkaBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, config.kafkaTopicPrefix() + "-" + group);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        // Offsets are committed by hand, after the work for a message is finished. If the process
        // dies in between, the message is delivered again: at-least-once.
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        // A group that has never committed starts from the beginning, so a request published
        // before the consumer finished joining the group is not missed.
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        // Cooperative rebalancing: when a worker joins or leaves, only the partitions that change
        // hands are paused. The default protocol stops every consumer of the group until all of
        // them have rejoined, and a worker in the middle of a slow EIA call cannot rejoin.
        props.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, CooperativeStickyAssignor.class.getName());
        // Members learn about a rebalance on their next heartbeat. The default interval (3 s)
        // made every run spend several seconds just forming the group.
        props.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 300);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, (int) maxPollInterval.toMillis());
        return new KafkaConsumer<>(props);
    }

    Map<String, String> describe() {
        return Map.of("bootstrap", config.kafkaBootstrapServers(), "requests", requestsTopic(), "results",
                resultsTopic());
    }

    /** The broker could not be reached. Nothing was requested from EIA and nothing was stored. */
    public static class KafkaUnavailableException extends RuntimeException {
        public KafkaUnavailableException(String bootstrap, Throwable cause) {
            super("Kafka is not reachable at " + bootstrap + " (" + rootMessage(cause)
                    + "). Start it with 'docker compose up -d kafka' or set KAFKA_BOOTSTRAP_SERVERS.", cause);
        }

        private static String rootMessage(Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            return root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
        }
    }
}
