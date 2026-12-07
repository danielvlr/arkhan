package io.outageexplorer.api.catalog;

import io.outageexplorer.api.AppProperties;
import io.outageexplorer.api.error.ApiException;
import io.outageexplorer.api.query.QueryEngine;
import io.outageexplorer.api.query.QueryEngine.TableInfo;
import io.outageexplorer.api.security.AccessPolicy;
import io.outageexplorer.api.security.AppUser;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** The catalog and data-preview capabilities. */
@Service
public class DatasetService {

    public record ColumnView(String name, String type, String description) {}

    public record DatasetView(String name, String title, String description, Sensitivity sensitivity, String grain,
            boolean available, Long rowCount, List<ColumnView> columns, boolean filterByPeriod,
            boolean filterByFacility, DatasetDef.Metric metric) {}

    public record Page(String dataset, List<ColumnView> columns, List<List<Object>> rows, int page, int size,
            long totalRows, long totalPages) {}

    private static final int DEFAULT_PAGE_SIZE = 50;

    private final Catalog catalog;
    private final AccessPolicy policy;
    private final QueryEngine engine;
    private final AppProperties.Query limits;

    public DatasetService(Catalog catalog, AccessPolicy policy, QueryEngine engine, AppProperties properties) {
        this.catalog = catalog;
        this.policy = policy;
        this.engine = engine;
        this.limits = properties.query();
    }

    /** Only the datasets this user may read. The others are not mentioned at all. */
    public List<DatasetView> list(AppUser user) {
        return catalog.all().stream().filter(dataset -> policy.canRead(user.role(), dataset)).map(this::view)
                .toList();
    }

    public DatasetView describe(AppUser user, String name) {
        return view(authorized(user, name));
    }

    /**
     * One page of a dataset, optionally filtered by date range and facility.
     * Values are bound as parameters; the only identifiers in the SQL come from the catalog.
     */
    public Page preview(AppUser user, String name, LocalDate from, LocalDate to, String facility, int page,
            Integer requestedSize) {
        DatasetDef dataset = authorized(user, name);
        int size = requestedSize != null ? requestedSize : Math.min(DEFAULT_PAGE_SIZE, limits.maxPageSize());
        if (page < 0 || size < 1 || size > limits.maxPageSize()) {
            throw ApiException.badRequest("INVALID_REQUEST", "page must be >= 0 and size between 1 and "
                    + limits.maxPageSize());
        }
        if ((from != null || to != null) && dataset.periodColumn() == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "Dataset '" + dataset.name() + "' has no date to filter on");
        }
        if (facility != null && dataset.facilityColumn() == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "Dataset '" + dataset.name()
                    + "' has no facility to filter on");
        }
        TableInfo info = engine.info(dataset.name()).orElseThrow(() -> new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "DATA_NOT_LOADED",
                "Dataset '" + dataset.name() + "' has no data yet; an Admin needs to run a refresh"));

        List<String> conditions = new ArrayList<>();
        List<Object> parameters = new ArrayList<>();
        // Dates are bound as ISO text and cast in SQL: no JDBC date type, so no time zone can
        // shift the day on the way in.
        if (from != null) {
            conditions.add(dataset.periodColumn() + " >= CAST(? AS DATE)");
            parameters.add(from.toString());
        }
        if (to != null) {
            conditions.add(dataset.periodColumn() + " <= CAST(? AS DATE)");
            parameters.add(to.toString());
        }
        if (facility != null) {
            conditions.add(dataset.facilityColumn() + " = ?");
            parameters.add(facility);
        }
        String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);

        try (Connection connection = engine.connect(user.role())) {
            long total;
            try (PreparedStatement count = connection.prepareStatement("SELECT count(*) FROM " + dataset.name() + where)) {
                bind(count, parameters);
                try (ResultSet rs = count.executeQuery()) {
                    rs.next();
                    total = rs.getLong(1);
                }
            }
            List<List<Object>> rows = new ArrayList<>();
            // A total order makes pages stable: the same row never shows up on two pages.
            String sql = "SELECT * FROM " + dataset.name() + where + " ORDER BY " + String.join(", ", dataset.orderBy())
                    + " LIMIT ? OFFSET ?";
            try (PreparedStatement select = connection.prepareStatement(sql)) {
                List<Object> all = new ArrayList<>(parameters);
                all.add(size);
                all.add((long) page * size);
                bind(select, all);
                try (ResultSet rs = select.executeQuery()) {
                    ResultSetMetaData meta = rs.getMetaData();
                    while (rs.next()) {
                        List<Object> row = new ArrayList<>();
                        for (int i = 1; i <= meta.getColumnCount(); i++) {
                            Object value = rs.getObject(i);
                            row.add(value == null || value instanceof Number || value instanceof Boolean ? value
                                    : value.toString());
                        }
                        rows.add(row);
                    }
                }
            }
            return new Page(dataset.name(), columns(dataset, info), rows, page, size, total,
                    (total + size - 1) / size);
        } catch (SQLException e) {
            throw new IllegalStateException("Preview of " + dataset.name() + " failed: " + e.getMessage(), e);
        }
    }

    /** Finds the dataset and checks access. Runs before any data is read. */
    private DatasetDef authorized(AppUser user, String name) {
        DatasetDef dataset = catalog.find(name)
                .orElseThrow(() -> ApiException.notFound("DATASET_NOT_FOUND", "No dataset named '" + name + "'"));
        policy.requireRead(user, dataset);
        return dataset;
    }

    private DatasetView view(DatasetDef dataset) {
        TableInfo info = engine.info(dataset.name()).orElse(null);
        return new DatasetView(dataset.name(), dataset.title(), dataset.description(), dataset.sensitivity(),
                dataset.grain(), info != null, info == null ? null : info.rowCount(),
                info == null ? List.of() : columns(dataset, info), dataset.periodColumn() != null,
                dataset.facilityColumn() != null, dataset.metric());
    }

    private static List<ColumnView> columns(DatasetDef dataset, TableInfo info) {
        return info.columns().stream()
                .map(c -> new ColumnView(c.name(), c.type(), dataset.columns().get(c.name()))).toList();
    }

    private static void bind(PreparedStatement statement, List<Object> parameters) throws SQLException {
        for (int i = 0; i < parameters.size(); i++) {
            statement.setObject(i + 1, parameters.get(i));
        }
    }
}
