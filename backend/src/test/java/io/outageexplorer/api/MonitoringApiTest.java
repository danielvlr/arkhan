package io.outageexplorer.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import io.outageexplorer.connector.ConnectorConfig;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

class MonitoringApiTest extends ApiTestSupport {

    private String scrape() throws Exception {
        MvcResult result = mvc.perform(get("/actuator/prometheus").header("Authorization", "Bearer " + METRICS_TOKEN))
                .andReturn();
        assertThat(status(result)).isEqualTo(200);
        return result.getResponse().getContentAsString();
    }

    @Test
    void metricsAreClosedWithoutTheScrapeTokenEvenToASignedInAdmin() throws Exception {
        assertThat(status(mvc.perform(get("/actuator/prometheus")).andReturn())).isEqualTo(401);
        assertThat(status(mvc.perform(get("/actuator/prometheus").header("Authorization", "Bearer wrong")).andReturn()))
                .isEqualTo(401);
        assertThat(status(fetch("admin", "/actuator/prometheus"))).isEqualTo(401);
    }

    @Test
    void theScrapeTokenOpensNothingButTheMetrics() throws Exception {
        MvcResult result = mvc.perform(get("/api/datasets").header("Authorization", "Bearer " + METRICS_TOKEN))
                .andReturn();

        assertThat(status(result)).isEqualTo(401);
    }

    @Test
    void dataFreshnessAndVolumeArePublishedAsMetrics() throws Exception {
        String metrics = scrape();

        // the test data ends in 2024, so the gauge is a timestamp in that year or later
        assertThat(metrics).containsPattern("outage_data_latest_period_timestamp_seconds\\{[^}]*} 1\\.7\\d+E9");
        assertThat(metrics).containsPattern("outage_dataset_rows\\{[^}]*dataset=\"fact_generator_outage\"[^}]*} \\d+");
        assertThat(metrics).contains("outage_refresh_last_succeeded", "outage_refresh_running");
    }

    @Test
    void queriesDenialsAndLoginsAreCountedByOutcome() throws Exception {
        query("analyst", "SELECT 1");
        query("viewer", "SELECT * FROM dim_facility");
        query("analyst", "DROP TABLE dim_facility");
        fetch("viewer", "/api/datasets/dim_facility");
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"analyst\",\"password\":\"wrong\"}")).andReturn();

        String metrics = scrape();

        assertThat(metrics).containsPattern("outage_query_duration_seconds_count\\{[^}]*outcome=\"ok\"[^}]*role=\"ANALYST\"");
        assertThat(metrics).containsPattern("outage_query_duration_seconds_count\\{[^}]*outcome=\"forbidden\"[^}]*role=\"VIEWER\"");
        assertThat(metrics).containsPattern("outage_query_duration_seconds_count\\{[^}]*outcome=\"invalid\"");
        assertThat(metrics).containsPattern("outage_access_denied_total\\{[^}]*capability=\"dataset\"[^}]*role=\"VIEWER\"");
        assertThat(metrics).containsPattern("outage_logins_total\\{[^}]*outcome=\"failure\"");
        assertThat(metrics).containsPattern("outage_logins_total\\{[^}]*outcome=\"success\"");
    }

    @Test
    void everyUserIsToldTheDataIsStaleButOnlyAdminHearsAboutAFailedRefresh() throws Exception {
        refreshRunner.reset();
        refreshRunner.failure = new ConnectorConfig.ConfigException("EIA_API_KEY is not set.");
        String job = body(mvc.perform(as("admin", post("/api/refresh"))).andReturn()).path("id").asText();
        for (int i = 0; i < 200 && body(fetch("admin", "/api/refresh/" + job)).path("status").asText().equals("RUNNING"); i++) {
            Thread.sleep(50);
        }
        refreshRunner.reset();

        JsonNode viewer = body(fetch("viewer", "/api/status"));
        JsonNode admin = body(fetch("admin", "/api/status"));

        assertThat(viewer.path("dataThrough").asText()).startsWith("2024-");
        assertThat(viewer.path("dataAgeDays").asLong()).isGreaterThan(300);
        assertThat(codes(viewer)).containsExactly("DATA_STALE");
        assertThat(codes(admin)).containsExactly("DATA_STALE", "REFRESH_FAILED");
        assertThat(admin.toString()).contains("EIA_API_KEY is not set");
        assertThat(scrape()).containsPattern("outage_refresh_last_succeeded\\{[^}]*} 0\\.0")
                .containsPattern("outage_refresh_runs_total\\{[^}]*status=\"FAILED\"");
    }

    @Test
    void statusNeedsASignedInUser() throws Exception {
        assertThat(status(mvc.perform(get("/api/status")).andReturn())).isEqualTo(401);
    }

    private static List<String> codes(JsonNode status) {
        List<String> codes = new ArrayList<>();
        status.path("alerts").forEach(alert -> codes.add(alert.path("code").asText()));
        return codes;
    }
}
