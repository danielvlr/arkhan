package io.outageexplorer.api.monitoring;

import io.outageexplorer.api.AppProperties;
import io.outageexplorer.api.catalog.Catalog;
import io.outageexplorer.api.catalog.DatasetDef;
import io.outageexplorer.api.monitoring.AppMetrics.DqCount;
import io.outageexplorer.api.query.QueryEngine;
import io.outageexplorer.api.security.Role;
import jakarta.annotation.PostConstruct;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * What is true about the served data right now: how recent it is and what the data-quality
 * checks found. Recomputed each time the query engine loads the model, published as metrics
 * (for Prometheus and its alert rules) and kept as a snapshot (for the in-app status banner).
 */
@Component
public class DataHealth {

    /** @param latestPeriod null when no data is loaded */
    public record Snapshot(LocalDate latestPeriod, java.time.Instant loadedAt, long errorFindings,
            long warningFindings, List<DqCount> findings) {}

    private static final Logger log = LoggerFactory.getLogger(DataHealth.class);

    private final QueryEngine engine;
    private final Catalog catalog;
    private final AppMetrics metrics;
    private final int staleAfterDays;
    private final Clock clock = Clock.systemUTC();
    private volatile Snapshot snapshot = new Snapshot(null, null, 0, 0, List.of());

    public DataHealth(QueryEngine engine, Catalog catalog, AppMetrics metrics, AppProperties properties) {
        this.engine = engine;
        this.catalog = catalog;
        this.metrics = metrics;
        this.staleAfterDays = properties.monitoring().staleAfterDays();
    }

    @PostConstruct
    void init() {
        engine.onReload(this::recompute);
        recompute();
    }

    public Snapshot snapshot() {
        return snapshot;
    }

    /** Days between the latest published day in the data and today (UTC); null without data. */
    public Long ageInDays() {
        LocalDate latest = snapshot.latestPeriod();
        return latest == null ? null : ChronoUnit.DAYS.between(latest, LocalDate.now(clock));
    }

    public boolean stale() {
        Long age = ageInDays();
        return age != null && age > staleAfterDays;
    }

    public int staleAfterDays() {
        return staleAfterDays;
    }

    private void recompute() {
        Map<String, Long> rows = new LinkedHashMap<>();
        for (DatasetDef dataset : catalog.all()) {
            engine.info(dataset.name()).ifPresent(info -> rows.put(dataset.name(), info.rowCount()));
        }
        LocalDate latest = null;
        List<DqCount> findings = new ArrayList<>();
        // Read through the Admin sandbox: this is the service looking at its own data, not a user.
        try (Connection connection = engine.connect(Role.ADMIN); Statement st = connection.createStatement()) {
            if (rows.containsKey("fact_national_outage")) {
                try (ResultSet rs = st.executeQuery("SELECT max(period) FROM fact_national_outage")) {
                    rs.next();
                    java.sql.Date max = rs.getDate(1);
                    latest = max == null ? null : max.toLocalDate();
                }
            }
            if (rows.containsKey("dq_issues")) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT check_id, severity, count(*) FROM dq_issues GROUP BY check_id, severity ORDER BY 1, 2")) {
                    while (rs.next()) {
                        findings.add(new DqCount(rs.getString(1), rs.getString(2), rs.getLong(3)));
                    }
                }
            }
        } catch (SQLException e) {
            log.error("Could not compute data health: {}", e.getMessage());
        }
        long errors = findings.stream().filter(f -> f.severity().equals("error")).mapToLong(DqCount::count).sum();
        long warnings = findings.stream().filter(f -> f.severity().equals("warning")).mapToLong(DqCount::count).sum();
        snapshot = new Snapshot(latest, engine.loadedAt(), errors, warnings, findings);
        metrics.dataLoaded(latest == null ? 0 : latest.atStartOfDay(ZoneOffset.UTC).toEpochSecond(),
                engine.loadedAt().getEpochSecond(), rows, findings);
        log.info("Data health: latest period {}, {} error findings, {} warning findings", latest, errors, warnings);
    }
}
