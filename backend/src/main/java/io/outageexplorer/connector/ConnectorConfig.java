package io.outageexplorer.connector;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Connector settings. Everything comes from environment variables so no secret lives in code.
 */
public record ConnectorConfig(
        String apiKey,
        URI baseUrl,
        Path dataDir,
        int pageSize,
        int maxAttempts,
        Duration baseBackoff,
        Duration minRequestInterval,
        Duration requestTimeout,
        int lookbackDays,
        double maxRejectRatio,
        int parallelism,
        String kafkaBootstrapServers,
        String kafkaTopicPrefix,
        Duration runTimeout) {

    public static final String DEFAULT_BASE_URL = "https://api.eia.gov/v2";
    /** EIA caps JSON responses at 5000 rows. */
    public static final int MAX_PAGE_SIZE = 5000;

    public ConnectorConfig {
        if (apiKey == null || apiKey.isBlank()) {
            throw new ConfigException("EIA_API_KEY is not set. Copy .env.example to .env and add your key.");
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new ConfigException("EIA_PAGE_SIZE must be between 1 and " + MAX_PAGE_SIZE);
        }
        if (maxAttempts < 1) {
            throw new ConfigException("EIA_MAX_ATTEMPTS must be at least 1");
        }
        if (parallelism < 1 || parallelism > 8) {
            throw new ConfigException("EIA_PARALLELISM must be between 1 and 8");
        }
        if (kafkaBootstrapServers == null || kafkaBootstrapServers.isBlank()) {
            throw new ConfigException("KAFKA_BOOTSTRAP_SERVERS must not be empty");
        }
        if (kafkaTopicPrefix == null || !kafkaTopicPrefix.matches("[A-Za-z0-9._-]+")) {
            throw new ConfigException("KAFKA_TOPIC_PREFIX may only contain letters, digits, '.', '_' and '-'");
        }
        if (maxRejectRatio < 0 || maxRejectRatio > 1) {
            throw new ConfigException("EIA_MAX_REJECT_RATIO must be between 0 and 1");
        }
    }

    public static ConnectorConfig fromEnv(Map<String, String> env) {
        try {
            return new ConnectorConfig(
                    env.get("EIA_API_KEY"),
                    URI.create(env.getOrDefault("EIA_BASE_URL", DEFAULT_BASE_URL)),
                    dataDir(env),
                    Integer.parseInt(env.getOrDefault("EIA_PAGE_SIZE", "5000")),
                    Integer.parseInt(env.getOrDefault("EIA_MAX_ATTEMPTS", "5")),
                    Duration.ofMillis(Long.parseLong(env.getOrDefault("EIA_BASE_BACKOFF_MS", "1000"))),
                    Duration.ofMillis(Long.parseLong(env.getOrDefault("EIA_MIN_REQUEST_INTERVAL_MS", "250"))),
                    Duration.ofSeconds(Long.parseLong(env.getOrDefault("EIA_REQUEST_TIMEOUT_S", "60"))),
                    Integer.parseInt(env.getOrDefault("EIA_LOOKBACK_DAYS", "30")),
                    Double.parseDouble(env.getOrDefault("EIA_MAX_REJECT_RATIO", "0.01")),
                    Integer.parseInt(env.getOrDefault("EIA_PARALLELISM", "4")),
                    env.getOrDefault("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092"),
                    env.getOrDefault("KAFKA_TOPIC_PREFIX", "outage"),
                    Duration.ofSeconds(Long.parseLong(env.getOrDefault("EIA_RUN_TIMEOUT_S", "1800"))));
        } catch (NumberFormatException e) {
            throw new ConfigException("Invalid numeric setting: " + e.getMessage());
        }
    }

    /**
     * Where data lives: OUTAGE_DATA_DIR if set, otherwise {@code data/} at the repository root,
     * whether the process was started from the root or from {@code backend/}.
     */
    public static Path dataDir(Map<String, String> env) {
        String configured = env.get("OUTAGE_DATA_DIR");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        return Files.exists(Path.of("pom.xml")) ? Path.of("..", "data") : Path.of("data");
    }

    /** Never print the key: records generate a toString that would. */
    @Override
    public String toString() {
        return "ConnectorConfig[baseUrl=" + baseUrl + ", dataDir=" + dataDir + ", pageSize=" + pageSize
                + ", maxAttempts=" + maxAttempts + ", lookbackDays=" + lookbackDays + ", parallelism=" + parallelism
                + ", kafka=" + kafkaBootstrapServers + ", topicPrefix=" + kafkaTopicPrefix + ", apiKey=***]";
    }

    public static class ConfigException extends RuntimeException {
        public ConfigException(String message) {
            super(message);
        }
    }
}
