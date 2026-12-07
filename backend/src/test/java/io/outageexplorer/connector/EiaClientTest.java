package io.outageexplorer.connector;

import static io.outageexplorer.connector.StubEia.fixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import io.outageexplorer.connector.StubEia.Reply;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EiaClientTest {

    private StubEia stub;
    private final List<Duration> sleeps = new ArrayList<>();
    private EiaClient client;

    @BeforeEach
    void setUp() {
        stub = new StubEia();
        client = new EiaClient(stub.config(Path.of("unused"), 2), sleeps::add);
    }

    @AfterEach
    void tearDown() {
        stub.close();
    }

    @Test
    void paginatesUntilTotalIsReached() {
        stub.enqueue(Reply.ok(fixture("facility_page1.json")), Reply.ok(fixture("facility_page2.json")),
                Reply.ok(fixture("facility_page3.json")));

        List<JsonNode> rows = client.fetchAll(Route.FACILITY, null);

        assertThat(rows).hasSize(5);
        assertThat(stub.requests()).hasSize(3);
        assertThat(stub.requests().get(0)).contains("offset=0&length=2");
        assertThat(stub.requests().get(1)).contains("offset=2&length=2");
        assertThat(stub.requests().get(2)).contains("offset=4&length=2");
    }

    @Test
    void requestCarriesKeyColumnsStableSortAndStart() {
        stub.enqueue(Reply.ok("{\"response\":{\"total\":\"0\",\"data\":[]}}"));

        client.fetchAll(Route.GENERATOR, LocalDate.parse("2024-03-01"));

        String uri = stub.requests().get(0);
        assertThat(uri).startsWith("/v2/nuclear-outages/generator-nuclear-outages/data/?");
        assertThat(uri).contains("api_key=test-key-123", "frequency=daily", "start=2024-03-01");
        assertThat(uri).contains("data%5B0%5D=capacity", "data%5B1%5D=outage", "data%5B2%5D=percentOutage");
        assertThat(uri).contains("sort%5B0%5D%5Bcolumn%5D=period", "sort%5B1%5D%5Bcolumn%5D=facility",
                "sort%5B2%5D%5Bcolumn%5D=generator");
    }

    @Test
    void badCredentialsFailImmediatelyWithoutRetry() {
        stub.enqueue(Reply.status(403, fixture("error_403_invalid_key.json")));

        assertThatThrownBy(() -> client.fetchAll(Route.NATIONAL, null))
                .isInstanceOf(EiaException.Auth.class)
                .hasMessageContaining("403")
                .hasMessageContaining("API_KEY_INVALID An invalid api_key was supplied")
                .hasMessageNotContaining("test-key-123");
        assertThat(stub.requests()).hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void otherClientErrorsAreNotRetried() {
        stub.enqueue(Reply.status(400, "{\"error\":\"Invalid frequency\",\"code\":400}"));

        assertThatThrownBy(() -> client.fetchAll(Route.NATIONAL, null))
                .isInstanceOf(EiaException.BadRequest.class)
                .hasMessageContaining("Invalid frequency")
                .hasMessageNotContaining("test-key-123");
        assertThat(stub.requests()).hasSize(1);
    }

    @Test
    void serverErrorsAreRetriedWithBackoffThenSucceed() {
        stub.enqueue(Reply.status(500, "boom"), Reply.status(503, "busy"),
                Reply.ok(fixture("facility_page3.json").replace("\"total\":\"5\"", "\"total\":\"1\"")));

        List<JsonNode> rows = client.fetchAll(Route.FACILITY, null);

        assertThat(rows).hasSize(1);
        assertThat(stub.requests()).hasSize(3);
        assertThat(sleeps).hasSize(2);
        // exponential: the second wait is drawn from a window twice as large as the first
        assertThat(sleeps.get(0)).isBetween(Duration.ofMillis(50), Duration.ofMillis(100));
        assertThat(sleeps.get(1)).isBetween(Duration.ofMillis(100), Duration.ofMillis(200));
    }

    @Test
    void rateLimitHonoursRetryAfterHeader() {
        stub.enqueue(new Reply(429, "{\"error\":\"rate limited\"}", Map.of("Retry-After", "7")),
                Reply.ok("{\"response\":{\"total\":\"0\",\"data\":[]}}"));

        client.fetchAll(Route.NATIONAL, null);

        assertThat(sleeps).containsExactly(Duration.ofSeconds(7));
    }

    @Test
    void givesUpAfterMaxAttemptsAndRedactsTheKey() {
        stub.respondWith(uri -> Reply.status(502, "bad gateway"));

        assertThatThrownBy(() -> client.fetchAll(Route.NATIONAL, null))
                .isInstanceOf(EiaException.Unavailable.class)
                .hasMessageContaining("after 4 attempts")
                .hasMessageContaining("api_key=***")
                .hasMessageNotContaining("test-key-123");
        assertThat(stub.requests()).hasSize(4);
    }

    @Test
    void truncatedBodyIsRetriedThenReportedAsUnavailable() {
        stub.respondWith(uri -> Reply.ok("{\"response\":{\"total\":\"3\",\"data\":[{\"period\":"));

        assertThatThrownBy(() -> client.fetchAll(Route.NATIONAL, null))
                .isInstanceOf(EiaException.Unavailable.class)
                .hasMessageContaining("unparseable JSON");
        assertThat(stub.requests()).hasSize(4);
    }

    @Test
    void emptyPageBeforeTotalIsAnError() {
        stub.enqueue(Reply.ok(fixture("facility_page1.json")),
                Reply.ok("{\"response\":{\"total\":\"5\",\"data\":[]}}"));

        assertThatThrownBy(() -> client.fetchAll(Route.FACILITY, null))
                .isInstanceOf(EiaException.Inconsistent.class)
                .hasMessageContaining("empty page");
    }

    @Test
    void totalChangingMidPaginationIsAnError() {
        stub.enqueue(Reply.ok(fixture("facility_page1.json")),
                Reply.ok(fixture("facility_page2.json").replace("\"total\":\"5\"", "\"total\":\"7\"")));

        assertThatThrownBy(() -> client.fetchAll(Route.FACILITY, null))
                .isInstanceOf(EiaException.Inconsistent.class)
                .hasMessageContaining("total changed");
    }
}
