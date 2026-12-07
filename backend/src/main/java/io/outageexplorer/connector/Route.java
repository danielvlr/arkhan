package io.outageexplorer.connector;

import java.util.List;

/**
 * The three EIA nuclear-outage routes. Each one is a different grain of the same daily series.
 * {@code keyColumns} is the natural key we deduplicate on when merging into the stored Parquet.
 */
public enum Route {
    NATIONAL("us-nuclear-outages", "national", List.of("period")),
    FACILITY("facility-nuclear-outages", "facility", List.of("period", "facility_id")),
    GENERATOR("generator-nuclear-outages", "generator", List.of("period", "facility_id", "generator_id"));

    private final String apiPath;
    private final String datasetName;
    private final List<String> keyColumns;

    Route(String apiPath, String datasetName, List<String> keyColumns) {
        this.apiPath = apiPath;
        this.datasetName = datasetName;
        this.keyColumns = keyColumns;
    }

    public String apiPath() {
        return apiPath;
    }

    /** Folder / logical name used on disk and in run metadata. */
    public String datasetName() {
        return datasetName;
    }

    public List<String> keyColumns() {
        return keyColumns;
    }

    public boolean hasFacility() {
        return this != NATIONAL;
    }

    public boolean hasGenerator() {
        return this == GENERATOR;
    }
}
