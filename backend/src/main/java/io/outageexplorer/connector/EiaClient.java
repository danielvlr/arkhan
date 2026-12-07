package io.outageexplorer.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin HTTP client for the EIA v2 nuclear-outages routes: builds the request, paginates,
 * retries what is worth retrying and fails fast on what is not.
 */
public class EiaClient {

    private static final Logger log = LoggerFactory.getLogger(EiaClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(60);

    /** Lets tests run retries without really sleeping. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    public record Page(long total, List<JsonNode> rows) {}

    private final ConnectorConfig config;
    private final HttpClient http;
    private final Sleeper sleeper;
    private final Object gate = new Object();
    private long nextSlotNanos;

    public EiaClient(ConnectorConfig config) {
        this(config, d -> Thread.sleep(d.toMillis()));
    }

    public EiaClient(ConnectorConfig config, Sleeper sleeper) {
        this.config = config;
        this.sleeper = sleeper;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    }

    /** What a paginated read delivered versus what the API claimed it would. */
    public record Fetched(long rows, long reportedTotal) {}

    /** What the route's metadata endpoint says is available. */
    public record RouteMetadata(LocalDate startPeriod, LocalDate endPeriod, Set<String> dataColumns,
            Set<String> facets) {}

    /** Convenience for small extracts and tests: collects every page in memory. */
    public List<JsonNode> fetchAll(Route route, LocalDate start) {
        List<JsonNode> all = new ArrayList<>();
        fetchAll(route, start, null, all::addAll);
        return all;
    }

    /**
     * Streams every row of a route between {@code start} and {@code end} (both inclusive, null =
     * unbounded) to {@code pageConsumer}, one page at a time.
     *
     * <p>The read ends at the first page shorter than the page size. {@code response.total} is NOT
     * used to decide when to stop, because it cannot be trusted: on the facility route it reports
     * the generator-grain row count (e.g. total=93 for a day that has 54 facility rows). When the
     * rows delivered differ from the total, the end is confirmed with one extra request that must
     * come back empty; otherwise a truncated page could pass for the last one.
     */
    public Fetched fetchAll(Route route, LocalDate start, LocalDate end, Consumer<List<JsonNode>> pageConsumer) {
        long fetched = 0;
        int offset = 0;
        long total = -1;
        while (true) {
            Page page = fetchPage(route, start, end, offset);
            if (total >= 0 && page.total() != total) {
                // The result set changed between pages (EIA published mid-run): offsets are no longer comparable.
                throw new EiaException.Inconsistent(route.datasetName() + ": total changed from " + total + " to "
                        + page.total() + " while paginating");
            }
            total = page.total();
            int size = page.rows().size();
            pageConsumer.accept(page.rows());
            fetched += size;
            log.info("{}: fetched {} rows (offset {}, reported total {})", route.datasetName(), fetched, offset,
                    total);
            if (size < config.pageSize()) {
                if (fetched != total && size > 0) {
                    Page probe = fetchPage(route, start, end, offset + size);
                    if (!probe.rows().isEmpty()) {
                        throw new EiaException.Inconsistent(route.datasetName() + ": page at offset " + offset
                                + " had " + size + " rows (page size " + config.pageSize()
                                + ") but more rows follow it");
                    }
                }
                break;
            }
            offset += size;
        }
        if (fetched != total) {
            log.warn("{}: API reported total={} but delivered {} rows for {}..{}", route.datasetName(), total,
                    fetched, start, end);
        }
        return new Fetched(fetched, total);
    }

    /** Reads the route's metadata: available period range, data columns and facets. */
    public RouteMetadata fetchMetadata(Route route) {
        String base = config.baseUrl().toString().replaceAll("/+$", "");
        URI uri = URI.create(base + "/nuclear-outages/" + route.apiPath() + "/?api_key=" + config.apiKey());
        return get(route, uri, body -> {
            JsonNode response = readTree(body).get("response");
            if (response == null || !response.has("startPeriod") || !response.has("endPeriod")) {
                throw new MalformedPayload("metadata has no response.startPeriod / endPeriod");
            }
            Set<String> columns = new TreeSet<>();
            response.path("data").fieldNames().forEachRemaining(columns::add);
            Set<String> facets = new TreeSet<>();
            response.path("facets").forEach(f -> facets.add(f.path("id").asText()));
            try {
                return new RouteMetadata(LocalDate.parse(response.get("startPeriod").asText()),
                        LocalDate.parse(response.get("endPeriod").asText()), columns, facets);
            } catch (java.time.format.DateTimeParseException e) {
                throw new MalformedPayload("metadata period is not a date: " + e.getMessage());
            }
        });
    }

    Page fetchPage(Route route, LocalDate start, LocalDate end, int offset) {
        return get(route, buildUri(route, start, end, offset), body -> parse(route, body));
    }

    @FunctionalInterface
    private interface BodyParser<T> {
        T parse(String body) throws MalformedPayload;
    }

    /** GET with the retry policy: retry 429 / 5xx / IO errors / unreadable bodies, fail fast on other 4xx. */
    private <T> T get(Route route, URI uri, BodyParser<T> parser) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(config.requestTimeout())
                .header("Accept", "application/json")
                .GET()
                .build();

        Exception lastFailure = null;
        for (int attempt = 1; attempt <= config.maxAttempts(); attempt++) {
            Duration retryAfter = null;
            awaitTurn();
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status == 200) {
                    return parser.parse(response.body());
                }
                if (status == 401 || status == 403) {
                    throw new EiaException.Auth("EIA rejected the API key (HTTP " + status + "): "
                            + errorText(response.body()));
                }
                if (status != 429 && status < 500) {
                    throw new EiaException.BadRequest("EIA rejected the request (HTTP " + status + ") for "
                            + redact(uri) + ": " + errorText(response.body()));
                }
                retryAfter = retryAfter(response);
                lastFailure = new IOException("HTTP " + status);
            } catch (MalformedPayload | IOException e) {
                // Truncated bodies and dropped connections are transient more often than not.
                lastFailure = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EiaException.Unavailable("Interrupted while calling EIA", e);
            }
            if (attempt < config.maxAttempts()) {
                Duration wait = retryAfter != null ? retryAfter : backoff(attempt);
                log.warn("{}: attempt {}/{} failed ({}), retrying in {} ms", route.datasetName(), attempt,
                        config.maxAttempts(), lastFailure.getMessage(), wait.toMillis());
                pause(wait);
            }
        }
        throw new EiaException.Unavailable("EIA unavailable after " + config.maxAttempts() + " attempts for "
                + redact(uri) + ": " + lastFailure.getMessage(), lastFailure);
    }

    URI buildUri(Route route, LocalDate start, LocalDate end, int offset) {
        // Brackets are percent-encoded because java.net.URI rejects raw [ ] in a query string.
        StringBuilder q = new StringBuilder()
                .append("api_key=").append(config.apiKey())
                .append("&frequency=daily")
                .append("&data%5B0%5D=capacity&data%5B1%5D=outage&data%5B2%5D=percentOutage");
        // A total order over the natural key makes offset pagination stable: without it two pages
        // can overlap or skip rows that share a period.
        List<String> sortColumns = new ArrayList<>(List.of("period"));
        if (route.hasFacility()) {
            sortColumns.add("facility");
        }
        if (route.hasGenerator()) {
            sortColumns.add("generator");
        }
        for (int i = 0; i < sortColumns.size(); i++) {
            q.append("&sort%5B").append(i).append("%5D%5Bcolumn%5D=").append(sortColumns.get(i))
                    .append("&sort%5B").append(i).append("%5D%5Bdirection%5D=asc");
        }
        if (start != null) {
            q.append("&start=").append(start);
        }
        if (end != null) {
            q.append("&end=").append(end);
        }
        q.append("&offset=").append(offset).append("&length=").append(config.pageSize());
        String base = config.baseUrl().toString().replaceAll("/+$", "");
        return URI.create(base + "/nuclear-outages/" + route.apiPath() + "/data/?" + q);
    }

    private Page parse(Route route, String body) throws MalformedPayload {
        JsonNode root = readTree(body);
        JsonNode response = root.get("response");
        if (response == null || !response.has("data") || !response.get("data").isArray()
                || !response.has("total")) {
            throw new MalformedPayload("body has no response.data / response.total");
        }
        // Warnings sit at the top level of the body, beside "response". "incomplete return" is
        // sent on every page of a paginated read, so it is expected; anything else is worth a look.
        JsonNode warnings = root.get("warnings");
        if (warnings != null && warnings.isArray()) {
            for (JsonNode w : warnings) {
                if ("incomplete return".equals(w.path("warning").asText())) {
                    log.debug("{}: EIA warning: {}", route.datasetName(), w);
                } else {
                    log.warn("{}: EIA warning: {}", route.datasetName(), w);
                }
            }
        }
        long total;
        try {
            total = Long.parseLong(response.get("total").asText());
        } catch (NumberFormatException e) {
            throw new MalformedPayload("response.total is not a number: " + response.get("total"));
        }
        List<JsonNode> rows = new ArrayList<>();
        response.get("data").forEach(rows::add);
        return new Page(total, rows);
    }

    private static JsonNode readTree(String body) throws MalformedPayload {
        try {
            JsonNode root = JSON.readTree(body);
            if (root == null || !root.isObject()) {
                throw new MalformedPayload("body is not a JSON object");
            }
            return root;
        } catch (IOException e) {
            throw new MalformedPayload("unparseable JSON body: " + e.getMessage());
        }
    }

    private Duration backoff(int attempt) {
        long exp = config.baseBackoff().toMillis() * (1L << Math.min(attempt - 1, 10));
        long capped = Math.min(exp, MAX_BACKOFF.toMillis());
        // Full jitter so parallel clients do not retry in lockstep.
        return Duration.ofMillis(capped / 2 + ThreadLocalRandom.current().nextLong(capped / 2 + 1));
    }

    private static Duration retryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After").map(v -> {
            try {
                long seconds = Long.parseLong(v.trim());
                return Duration.ofSeconds(Math.min(Math.max(seconds, 0), MAX_BACKOFF.toSeconds()));
            } catch (NumberFormatException e) {
                return null; // HTTP-date form: fall back to exponential backoff
            }
        }).orElse(null);
    }

    /**
     * Client-wide rate gate: requests from all threads are spaced at least minRequestInterval
     * apart, so running windows in parallel cannot multiply the request rate.
     */
    private void awaitTurn() {
        long intervalNanos = config.minRequestInterval().toNanos();
        if (intervalNanos <= 0) {
            return;
        }
        long waitNanos;
        synchronized (gate) {
            long now = System.nanoTime();
            long slot = Math.max(now, nextSlotNanos);
            nextSlotNanos = slot + intervalNanos;
            waitNanos = slot - now;
        }
        pause(Duration.ofNanos(waitNanos));
    }

    private void pause(Duration duration) {
        if (duration.isZero() || duration.isNegative()) {
            return;
        }
        try {
            sleeper.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EiaException.Unavailable("Interrupted while waiting to call EIA", e);
        }
    }

    private static String errorText(String body) {
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode error = root.get("error");
            if (error != null) {
                if (error.isTextual()) {
                    return error.asText();
                }
                // Real shape: {"error":{"code":"API_KEY_INVALID","message":"..."}}
                return error.has("message")
                        ? error.path("code").asText("") + " " + error.get("message").asText()
                        : error.toString();
            }
        } catch (Exception ignored) {
            // fall through to the raw body
        }
        return body == null ? "" : body.substring(0, Math.min(body.length(), 200));
    }

    /** The key travels in the query string, so every URL we log or put in an exception is redacted. */
    static String redact(URI uri) {
        return uri.toString().replaceAll("api_key=[^&]*", "api_key=***");
    }

    private static final class MalformedPayload extends Exception {
        MalformedPayload(String message) {
            super(message);
        }
    }
}
