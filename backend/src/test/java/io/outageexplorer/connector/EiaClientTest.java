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
    void totalLargerThanTheRowsDeliveredIsToleratedAndReported() {
        // What the facility route really does: total counts generator rows, so it is never reached.
        stub.enqueue(Reply.ok(fixture("facility_page1.json")),
                Reply.ok("{\"response\":{\"total\":\"5\",\"data\":[]}}"));
        List<JsonNode> rows = new ArrayList<>();

        EiaClient.Fetched fetched = client.fetchAll(Route.FACILITY, null, null, rows::addAll);

        assertThat(fetched).isEqualTo(new EiaClient.Fetched(2, 5));
        assertThat(rows).hasSize(2);
    }

    @Test
    void shortLastPageWithWrongTotalIsConfirmedByAnEmptyProbe() {
        stub.enqueue(Reply.ok(fixture("facility_page3.json")), // 1 row, page size 2, total says 5
                Reply.ok("{\"response\":{\"total\":\"5\",\"data\":[]}}"));

        EiaClient.Fetched fetched = client.fetchAll(Route.FACILITY, null, null, page -> { });

        assertThat(fetched).isEqualTo(new EiaClient.Fetched(1, 5));
        assertThat(stub.requests()).hasSize(2);
        assertThat(stub.requests().get(1)).contains("offset=1&length=2");
    }

    @Test
    void shortPageFollowedByMoreRowsIsAnError() {
        // A truncated page must not be mistaken for the end of the data.
        stub.enqueue(Reply.ok(fixture("facility_page3.json")), Reply.ok(fixture("facility_page2.json")));

        assertThatThrownBy(() -> client.fetchAll(Route.FACILITY, null))
                .isInstanceOf(EiaException.Inconsistent.class)
                .hasMessageContaining("more rows follow");
    }

    @Test
    void endDateIsSentWhenGiven() {
        stub.enqueue(Reply.ok("{\"response\":{\"total\":\"0\",\"data\":[]}}"));

        client.fetchAll(Route.NATIONAL, LocalDate.parse("2024-01-01"), LocalDate.parse("2024-12-31"), page -> { });

        assertThat(stub.requests().get(0)).contains("start=2024-01-01&end=2024-12-31");
    }

    @Test
    void readsPeriodRangeColumnsAndFacetsFromRecordedMetadata() {
        stub.enqueue(Reply.ok(fixture("recorded/generator_metadata.json")));

        EiaClient.RouteMetadata metadata = client.fetchMetadata(Route.GENERATOR);

        assertThat(stub.requests().get(0)).startsWith("/v2/nuclear-outages/generator-nuclear-outages/?api_key=");
        assertThat(metadata.startPeriod()).isEqualTo(LocalDate.parse("2007-01-01"));
        assertThat(metadata.endPeriod()).isAfterOrEqualTo(LocalDate.parse("2026-12-01"));
        assertThat(metadata.dataColumns()).containsExactly("capacity", "outage", "percentOutage");
        assertThat(metadata.facets()).containsExactly("facility", "generator");
    }

    @Test
    void recordedDayParsesAndValidatesOnEveryRoute() {
        // Real responses for 2024-03-01. The facility one reports total=93 (the generator count)
        // while carrying 54 rows, which is why pagination cannot rely on total.
        java.util.Map<Route, int[]> expected = java.util.Map.of(Route.NATIONAL, new int[] {1, 1},
                Route.FACILITY, new int[] {54, 93}, Route.GENERATOR, new int[] {93, 93});
        EiaClient bigPages = new EiaClient(stub.config(Path.of("unused"), 5000), sleeps::add);
        expected.forEach((route, counts) -> {
            String file = "recorded/" + (route == Route.NATIONAL ? "us" : route.datasetName()) + "_2024-03-01.json";
            stub.enqueue(Reply.ok(fixture(file)));
            if (counts[0] != counts[1]) {
                // the client will probe past the short page to confirm it really was the last one
                stub.enqueue(Reply.ok("{\"response\":{\"total\":\"93\",\"data\":[]}}"));
            }
            List<JsonNode> rows = new ArrayList<>();

            EiaClient.Fetched fetched = bigPages.fetchAll(route, null, null, rows::addAll);

            assertThat(fetched).as(route.name()).isEqualTo(new EiaClient.Fetched(counts[0], counts[1]));
            assertThat(rows).as(route.name()).allMatch(r -> RowValidator.validate(route, r).valid());
        });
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
