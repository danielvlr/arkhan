package io.outageexplorer.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import io.outageexplorer.connector.ConnectorConfig;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

class RefreshApiTest extends ApiTestSupport {

    @BeforeEach
    void resetRunner() throws Exception {
        waitUntilIdle();
        refreshRunner.reset();
    }

    @ParameterizedTest
    @ValueSource(strings = {"viewer", "analyst"})
    void onlyAdminMayStartOrInspectARefresh(String user) throws Exception {
        MvcResult start = mvc.perform(as(user, post("/api/refresh"))).andReturn();
        MvcResult list = fetch(user, "/api/refresh");
        MvcResult one = fetch(user, "/api/refresh/any-id");

        assertThat(status(start)).isEqualTo(403);
        assertThat(errorCode(start)).isEqualTo("FORBIDDEN");
        assertThat(status(list)).isEqualTo(403);
        assertThat(status(one)).isEqualTo(403);
        assertThat(refreshRunner.loads.get()).isZero();
    }

    @Test
    void adminRefreshRunsInTheBackgroundAndTheNewDataBecomesQueryable() throws Exception {
        LocalDate newDay = LocalDate.of(2024, 2, 1);
        refreshRunner.dayToAdd = newDay;
        assertThat(rowsFor(newDay)).isZero();

        MvcResult start = mvc.perform(as("admin", post("/api/refresh")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"mode\":\"full\"}")).andReturn();

        assertThat(status(start)).isEqualTo(202);
        assertThat(body(start).path("mode").asText()).isEqualTo("FULL");
        assertThat(body(start).path("requestedBy").asText()).isEqualTo("admin");
        JsonNode finished = waitFor(body(start).path("id").asText());
        assertThat(finished.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(finished.path("finishedAt").asText()).isNotBlank();
        assertThat(finished.path("model").path("rows").path("fact_generator_outage").asLong()).isGreaterThan(30);
        assertThat(rowsFor(newDay)).isEqualTo(3);
        // the Viewer's sandbox was rebuilt too, and still holds only national data
        assertThat(status(query("viewer", "SELECT * FROM metric_fleet_offline_daily WHERE period = DATE '2024-02-01'")))
                .isEqualTo(200);
        assertThat(status(query("viewer", "SELECT * FROM fact_generator_outage"))).isEqualTo(403);
    }

    @Test
    void aSecondRefreshWhileOneIsRunningIsRefused() throws Exception {
        refreshRunner.release = new CountDownLatch(1);
        MvcResult first = mvc.perform(as("admin", post("/api/refresh"))).andReturn();

        MvcResult second = mvc.perform(as("admin", post("/api/refresh"))).andReturn();

        assertThat(status(first)).isEqualTo(202);
        assertThat(body(first).path("status").asText()).isEqualTo("RUNNING");
        assertThat(status(second)).isEqualTo(409);
        assertThat(errorCode(second)).isEqualTo("REFRESH_IN_PROGRESS");
        refreshRunner.release.countDown();
        assertThat(waitFor(body(first).path("id").asText()).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(refreshRunner.loads.get()).isEqualTo(1);
    }

    @Test
    void aFailedRefreshSaysWhyAndLeavesTheServedDataAlone() throws Exception {
        long before = total();
        refreshRunner.failure = new ConnectorConfig.ConfigException("EIA_API_KEY is not set.");

        MvcResult start = mvc.perform(as("admin", post("/api/refresh"))).andReturn();

        JsonNode finished = waitFor(body(start).path("id").asText());
        assertThat(finished.path("status").asText()).isEqualTo("FAILED");
        assertThat(finished.path("message").asText()).contains("EIA_API_KEY is not set");
        assertThat(total()).isEqualTo(before);
        assertThat(body(fetch("admin", "/api/refresh")).get(0).path("status").asText()).isEqualTo("FAILED");
    }

    @Test
    void unknownModeAndUnknownJobAreClientErrors() throws Exception {
        MvcResult badMode = mvc.perform(as("admin", post("/api/refresh")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"mode\":\"sideways\"}")).andReturn();

        assertThat(status(badMode)).isEqualTo(400);
        assertThat(status(fetch("admin", "/api/refresh/no-such-job"))).isEqualTo(404);
        assertThat(refreshRunner.loads.get()).isZero();
    }

    private long rowsFor(LocalDate day) throws Exception {
        return body(query("analyst", "SELECT count(*) FROM fact_generator_outage WHERE period = DATE '" + day + "'"))
                .path("rows").get(0).get(0).asLong();
    }

    private long total() throws Exception {
        return body(query("analyst", "SELECT count(*) FROM fact_generator_outage")).path("rows").get(0).get(0).asLong();
    }

    private JsonNode waitFor(String jobId) throws Exception {
        String admin = token("admin");
        for (int i = 0; i < 200; i++) {
            JsonNode job = body(mvc.perform(get("/api/refresh/" + jobId).header("Authorization", "Bearer " + admin))
                    .andReturn());
            if (!job.path("status").asText().equals("RUNNING")) {
                return job;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("refresh job " + jobId + " did not finish");
    }

    private void waitUntilIdle() throws Exception {
        String admin = token("admin");
        for (int i = 0; i < 200; i++) {
            JsonNode jobs = body(mvc.perform(get("/api/refresh").header("Authorization", "Bearer " + admin)).andReturn());
            if (jobs.isEmpty() || !jobs.get(0).path("status").asText().equals("RUNNING")) {
                return;
            }
            Thread.sleep(50);
        }
    }
}
