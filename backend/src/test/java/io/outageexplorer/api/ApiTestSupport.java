package io.outageexplorer.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.outageexplorer.api.refresh.RefreshRunner;
import io.outageexplorer.connector.Connector;
import io.outageexplorer.connector.OutageRow;
import io.outageexplorer.connector.ParquetStore;
import io.outageexplorer.connector.Route;
import io.outageexplorer.connector.RunReport;
import io.outageexplorer.model.ModelBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Starts the real application (security filter chain included) on a small data directory built
 * with the real connector store and model builder. Only the call to EIA is replaced.
 *
 * <p>The detail data carries a marker, {@link #SECRET}, as a facility name. Tests about the
 * Viewer assert that this string never appears in a response, whatever the status code says.
 */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability // Spring Boot switches metric exporters off in tests unless asked
@Import(ApiTestSupport.Fakes.class)
public abstract class ApiTestSupport {

    public static final String SECRET = "SECRET-PLANT-ALPHA";
    public static final String TOKEN_SECRET = "test-signing-secret-that-is-32-bytes-long!!";
    public static final String METRICS_TOKEN = "test-scrape-token";
    protected static final Path DATA_DIR = createDataDir();

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected ObjectMapper json;
    @Autowired
    protected FakeRefreshRunner refreshRunner;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.data-dir", DATA_DIR::toString);
        registry.add("app.auth.token-secret", () -> TOKEN_SECRET);
        registry.add("app.monitoring.metrics-token", () -> METRICS_TOKEN);
        registry.add("app.query.max-rows", () -> 5);
        registry.add("app.query.timeout-seconds", () -> 1);
        registry.add("app.query.max-page-size", () -> 20);
    }

    private static Path createDataDir() {
        try {
            Path dir = Files.createTempDirectory("outage-api-test");
            List<OutageRow> rows = new ArrayList<>();
            for (int day = 1; day <= 10; day++) {
                rows.addAll(day(LocalDate.of(2024, 1, day)));
            }
            store(dir, rows);
            new ModelBuilder(dir).build();
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Facility A (two units, named with the marker) and facility B (one unit). */
    static List<OutageRow> day(LocalDate date) {
        return List.of(
                new OutageRow(date, "A", SECRET, "1", 1000, date.getDayOfMonth() % 2 == 0 ? 1000 : 0, null),
                new OutageRow(date, "A", SECRET, "2", 600, 0, null),
                new OutageRow(date, "B", "Plant Beta", "1", 400, 100, null));
    }

    /** Stores generator rows and the facility and national rows that follow from them. */
    static void store(Path dir, List<OutageRow> generators) {
        ParquetStore store = new ParquetStore(dir);
        List<OutageRow> facilities = new ArrayList<>();
        List<OutageRow> national = new ArrayList<>();
        generators.stream().map(OutageRow::period).distinct().forEach(date -> {
            List<OutageRow> ofDay = generators.stream().filter(r -> r.period().equals(date)).toList();
            ofDay.stream().map(OutageRow::facilityId).distinct().forEach(id -> {
                List<OutageRow> units = ofDay.stream().filter(r -> r.facilityId().equals(id)).toList();
                facilities.add(new OutageRow(date, id, units.get(0).facilityName(), null,
                        units.stream().mapToDouble(OutageRow::capacityMw).sum(),
                        units.stream().mapToDouble(OutageRow::outageMw).sum(), null));
            });
            national.add(new OutageRow(date, null, null, null, ofDay.stream().mapToDouble(OutageRow::capacityMw).sum(),
                    ofDay.stream().mapToDouble(OutageRow::outageMw).sum(), null));
        });
        Instant now = Instant.now();
        String run = "test-" + System.nanoTime();
        store.merge(Route.NATIONAL, national, run, now);
        store.merge(Route.FACILITY, facilities, run, now);
        store.merge(Route.GENERATOR, generators, run, now);
    }

    // ---- request helpers

    protected String token(String user) throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", user, "password", user + "-demo")))).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).get("token").asText();
    }

    protected MockHttpServletRequestBuilder as(String user, MockHttpServletRequestBuilder request) throws Exception {
        return request.header("Authorization", "Bearer " + token(user));
    }

    protected MvcResult query(String user, String sql) throws Exception {
        return mvc.perform(as(user, post("/api/query")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("sql", sql)))).andReturn();
    }

    protected MvcResult fetch(String user, String path) throws Exception {
        return mvc.perform(as(user, get(path))).andReturn();
    }

    protected JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString());
    }

    protected static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    protected String errorCode(MvcResult result) throws Exception {
        return body(result).path("error").path("code").asText();
    }

    // ---- the one thing that is faked: the call to EIA

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        FakeRefreshRunner fakeRefreshRunner() {
            return new FakeRefreshRunner();
        }
    }

    /** Stands in for the EIA load. Optionally adds a day of data, blocks, or fails; the model build is real. */
    public static class FakeRefreshRunner implements RefreshRunner {
        public final AtomicInteger loads = new AtomicInteger();
        public volatile LocalDate dayToAdd;
        public volatile CountDownLatch release;
        public volatile RuntimeException failure;

        public void reset() {
            dayToAdd = null;
            release = null;
            failure = null;
            loads.set(0);
        }

        @Override
        public RunReport load(Connector.Mode mode) {
            loads.incrementAndGet();
            try {
                if (release != null) {
                    release.await();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (failure != null) {
                throw failure;
            }
            if (dayToAdd != null) {
                store(DATA_DIR, day(dayToAdd));
            }
            return new RunReport("fake-run", mode.name(), Instant.now(), Instant.now(), RunReport.Status.SUCCESS,
                    List.of());
        }

        @Override
        public ModelBuilder.ModelReport buildModel() {
            return new ModelBuilder(DATA_DIR).build();
        }
    }
}
