package io.outageexplorer.api.catalog;

import java.util.List;
import java.util.Map;

/**
 * Static description of one dataset, read from {@code catalog.json}.
 *
 * @param orderBy columns that give a total order, used to paginate previews deterministically
 * @param periodColumn the date column previews can filter on, or null
 * @param facilityColumn the facility column previews can filter on, or null
 * @param columns column name to description; types come from the loaded data, not from here
 * @param metric set on datasets that carry a named metric (US-08)
 */
public record DatasetDef(
        String name,
        String title,
        String description,
        Sensitivity sensitivity,
        String grain,
        List<String> orderBy,
        String periodColumn,
        String facilityColumn,
        Map<String, String> columns,
        Metric metric) {

    public record Metric(String name, String column, String definition, List<String> caveats) {}
}
