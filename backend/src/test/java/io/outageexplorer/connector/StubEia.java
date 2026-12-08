package io.outageexplorer.connector;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A local HTTP server that plays back scripted EIA responses, so tests exercise the real
 * HTTP client (status codes, headers, query strings) without the network.
 */
final class StubEia implements AutoCloseable {

    record Reply(int status, String body, Map<String, String> headers) {
        static Reply ok(String body) {
            return new Reply(200, body, Map.of());
        }

        static Reply status(int status, String body) {
            return new Reply(status, body, Map.of());
        }
    }

    private final HttpServer server;
    private final ConcurrentLinkedQueue<Reply> scripted = new ConcurrentLinkedQueue<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile Function<String, Reply> handler;

    StubEia() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            String uri = exchange.getRequestURI().toString();
            requests.add(uri);
            Reply reply = handler != null ? handler.apply(uri) : scripted.poll();
            if (reply == null) {
                reply = Reply.status(599, "{\"error\":\"stub has no reply left\"}");
            }
            byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
            reply.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        // The JDK server handles one request at a time unless given an executor; the connector
        // calls it from several workers at once.
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "stub-eia");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
    }

    /** Replies are consumed in order, one per request. */
    StubEia enqueue(Reply... replies) {
        scripted.addAll(List.of(replies));
        return this;
    }

    /** Alternative to the queue: compute the reply from the request URI. */
    StubEia respondWith(Function<String, Reply> handler) {
        this.handler = handler;
        return this;
    }

    List<String> requests() {
        return new ArrayList<>(requests);
    }

    URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v2");
    }

    ConnectorConfig config(Path dataDir, int pageSize) {
        return new ConnectorConfig("test-key-123", baseUrl(), dataDir, pageSize, 4, Duration.ofMillis(100),
                Duration.ZERO, Duration.ofSeconds(5), 30, 0.01, 2, "localhost:9092", "test", Duration.ofSeconds(60));
    }

    static String fixture(String name) {
        try (InputStream in = StubEia.class.getResourceAsStream("/eia/" + name)) {
            if (in == null) {
                throw new IllegalArgumentException("missing fixture " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
