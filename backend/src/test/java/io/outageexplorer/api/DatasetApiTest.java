package io.outageexplorer.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import io.outageexplorer.api.catalog.Catalog;
import io.outageexplorer.api.catalog.DatasetDef;
import io.outageexplorer.api.query.QueryEngine;
import io.outageexplorer.model.ModelBuilder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

class DatasetApiTest extends ApiTestSupport {

    @Autowired
    Catalog catalog;
    @Autowired
    QueryEngine engine;

    @Test
    void analystSeesEveryDatasetWithColumnsTypesAndRowCounts() throws Exception {
        JsonNode datasets = body(fetch("analyst", "/api/datasets"));

        assertThat(datasets).hasSize(8);
        JsonNode generator = find(datasets, "fact_generator_outage");
        assertThat(generator.path("sensitivity").asText()).isEqualTo("DETAIL");
        assertThat(generator.path("rowCount").asLong()).isGreaterThanOrEqualTo(30);
        assertThat(generator.path("filterByPeriod").asBoolean()).isTrue();
        assertThat(generator.path("filterByFacility").asBoolean()).isTrue();
        assertThat(generator.path("columns").get(0).toString())
                .isEqualTo("{\"name\":\"period\",\"type\":\"DATE\",\"description\":\"Published day.\"}");
    }

    @Test
    void theMetricDefinitionIsPartOfTheCatalog() throws Exception {
        JsonNode metric = body(fetch("viewer", "/api/datasets/metric_fleet_offline_daily")).path("metric");

        assertThat(metric.path("column").asText()).isEqualTo("offline_share_pct");
        assertThat(metric.path("definition").asText()).contains("sum(outage_mw) / sum(capacity_mw)");
        assertThat(metric.path("caveats")).isNotEmpty();
    }

    @Test
    void catalogCoversExactlyTheDatasetsTheModelBuildsAndDescribesEveryColumn() {
        List<String> names = catalog.all().stream().map(DatasetDef::name).toList();
        assertThat(names).containsExactlyInAnyOrderElementsOf(ModelBuilder.DATASETS);

        for (DatasetDef dataset : catalog.all()) {
            List<String> loaded = engine.info(dataset.name()).orElseThrow().columns().stream()
                    .map(QueryEngine.Column::name).toList();
            assertThat(dataset.columns().keySet()).as(dataset.name() + " column descriptions")
                    .containsExactlyInAnyOrderElementsOf(loaded);
            assertThat(loaded).as(dataset.name() + " orderBy").containsAll(dataset.orderBy());
        }
    }

    @Test
    void previewIsPaginatedByTheBackendInAStableOrder() throws Exception {
        JsonNode first = body(fetch("analyst", "/api/datasets/fact_generator_outage/rows?size=4&page=0"));
        JsonNode second = body(fetch("analyst", "/api/datasets/fact_generator_outage/rows?size=4&page=1"));

        assertThat(first.path("totalRows").asLong()).isGreaterThanOrEqualTo(30);
        assertThat(first.path("totalPages").asLong()).isEqualTo((first.path("totalRows").asLong() + 3) / 4);
        assertThat(keys(first)).containsExactly("2024-01-01/A/1", "2024-01-01/A/2", "2024-01-01/B/1", "2024-01-02/A/1");
        assertThat(keys(second)).containsExactly("2024-01-02/A/2", "2024-01-02/B/1", "2024-01-03/A/1", "2024-01-03/A/2");
    }

    @Test
    void previewFiltersByDateRangeAndFacility() throws Exception {
        JsonNode page = body(fetch("analyst",
                "/api/datasets/fact_generator_outage/rows?from=2024-01-03&to=2024-01-04&facility=A"));

        assertThat(page.path("totalRows").asLong()).isEqualTo(4);
        assertThat(keys(page)).containsExactly("2024-01-03/A/1", "2024-01-03/A/2", "2024-01-04/A/1", "2024-01-04/A/2");
    }

    @Test
    void facilityFilterIsAValueNotSql() throws Exception {
        MvcResult result = mvc.perform(as("analyst", get("/api/datasets/fact_generator_outage/rows"))
                .param("facility", "A' OR '1'='1")).andReturn();

        assertThat(status(result)).isEqualTo(200);
        assertThat(body(result).path("totalRows").asLong()).isZero();
    }

    @Test
    void badPreviewRequestsAreRefusedWithAReason() throws Exception {
        assertThat(errorCode(fetch("analyst", "/api/datasets/fact_generator_outage/rows?size=21")))
                .isEqualTo("INVALID_REQUEST"); // max page size is 20 in tests
        assertThat(errorCode(fetch("analyst", "/api/datasets/fact_generator_outage/rows?page=-1")))
                .isEqualTo("INVALID_REQUEST");
        assertThat(errorCode(fetch("analyst", "/api/datasets/fact_generator_outage/rows?from=yesterday")))
                .isEqualTo("INVALID_REQUEST");
        assertThat(errorCode(fetch("analyst", "/api/datasets/fact_national_outage/rows?facility=A")))
                .isEqualTo("INVALID_REQUEST");
        assertThat(errorCode(fetch("analyst", "/api/datasets/dim_facility/rows?from=2024-01-01")))
                .isEqualTo("INVALID_REQUEST");
        MvcResult unknown = fetch("analyst", "/api/datasets/no_such_dataset/rows");
        assertThat(status(unknown)).isEqualTo(404);
        assertThat(errorCode(unknown)).isEqualTo("DATASET_NOT_FOUND");
    }

    private static JsonNode find(JsonNode datasets, String name) {
        for (JsonNode dataset : datasets) {
            if (dataset.path("name").asText().equals(name)) {
                return dataset;
            }
        }
        throw new AssertionError("dataset " + name + " not listed");
    }

    private static List<String> keys(JsonNode page) {
        List<String> keys = new ArrayList<>();
        page.path("rows").forEach(row -> keys.add(row.get(0).asText() + "/" + row.get(1).asText() + "/"
                + row.get(2).asText()));
        return keys;
    }
}
