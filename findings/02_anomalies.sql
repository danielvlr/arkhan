-- A1. A day EIA did not publish: missing from every grain
SELECT period, has_national, has_facility, has_generator FROM dq_reconciliation_daily WHERE status = 'incomplete'
;
SELECT period, dayname(period) AS weekday, has_data, capacity_mw, outage_mw, offline_share_pct
FROM metric_fleet_offline_daily WHERE period BETWEEN DATE '2026-11-24' AND DATE '2026-11-28' ORDER BY period
;
-- A2. Units that vanish from the publication and come back. Totals per unit.
SELECT d.facility_name, g.generator_id, g.first_period, g.last_period, g.days_reported, g.days_absent, g.latest_capacity_mw
FROM dim_generator g JOIN dim_facility d USING (facility_id) WHERE g.days_absent > 0 ORDER BY g.days_absent DESC
;
-- A2. River Bend Station by year: days listed, by weekday type
SELECT year(period) AS yr, count(*) AS days_listed,
       count(*) FILTER (WHERE dayofweek(period) IN (0, 6)) AS weekend_days_listed
FROM fact_generator_outage WHERE facility_id = '6462' AND year(period) BETWEEN 2012 AND 2019 GROUP BY 1 ORDER BY 1
;
-- A2. River Bend vs Watts Bar 2, 2015-10-27..2016-02-29: which of the two is listed each day
WITH days AS (SELECT period FROM fact_national_outage WHERE period BETWEEN DATE '2015-10-27' AND DATE '2016-02-29'),
     rb AS (SELECT period FROM fact_generator_outage WHERE facility_id = '6462'),
     wb AS (SELECT period FROM fact_generator_outage WHERE facility_id = '7722' AND generator_id = '2')
SELECT (rb.period IS NOT NULL) AS river_bend_listed, (wb.period IS NOT NULL) AS watts_bar_2_listed, count(*) AS days
FROM days LEFT JOIN rb USING (period) LEFT JOIN wb USING (period) GROUP BY 1, 2 ORDER BY 1, 2
;
-- A2. Effect on the fleet: one week of national capacity while River Bend flips in and out
SELECT period, dayname(period) AS weekday, capacity_mw, units_reporting, offline_share_pct
FROM metric_fleet_offline_daily WHERE period BETWEEN DATE '2015-06-04' AND DATE '2015-06-10' ORDER BY period
;
-- A3. Units listed at 100% outage for a year or more
SELECT d.facility_name, i.generator_id, i.period AS streak_start, i.period_end AS streak_end, i.detail
FROM dq_issues i JOIN dim_facility d USING (facility_id) WHERE i.check_id = 'long_full_outage' ORDER BY i.period
;
-- A3. The day three dead units were delisted: the share drops by 4.2 points overnight
SELECT period, capacity_mw, outage_mw, offline_share_pct, units_reporting, units_fully_offline,
       long_outage_capacity_mw, offline_share_excl_long_outage_pct
FROM metric_fleet_offline_daily WHERE period IN (DATE '2012-12-31', DATE '2013-01-01') ORDER BY period
;
SELECT d.facility_name, g.generator_id, g.capacity_mw, g.outage_mw, g.full_outage_streak_days
FROM fact_generator_outage g JOIN dim_facility d USING (facility_id)
WHERE g.period = DATE '2012-12-31'
  AND (g.facility_id, g.generator_id) IN (SELECT facility_id, generator_id FROM dim_generator WHERE last_period = DATE '2012-12-31')
ORDER BY 1, 2
;
-- A3. Units EIA stopped listing: last listed day, and whether the unit was running on it
SELECT d.facility_name, g.generator_id, g.last_period, f.capacity_mw, f.outage_mw, f.full_outage_streak_days
FROM dim_generator g JOIN dim_facility d USING (facility_id)
JOIN fact_generator_outage f ON f.facility_id = g.facility_id AND f.generator_id = g.generator_id AND f.period = g.last_period
WHERE NOT g.is_active ORDER BY g.last_period
;
-- A4. Indian Point 2: zero capacity, zero outage, and a percentage that still climbs
SELECT period, capacity_mw, outage_mw, outage_pct, percent_outage_reported
FROM fact_generator_outage WHERE facility_id = '2497'
  AND period IN (DATE '2019-12-31', DATE '2020-01-01', DATE '2020-03-17', DATE '2020-03-18', DATE '2020-03-25', DATE '2020-03-31')
ORDER BY period
;
SELECT check_id, period, period_end, detail FROM dq_issues WHERE facility_id = '2497' AND check_id IN ('zero_capacity', 'percent_not_derivable')
;
-- A5. Capacity is seasonal: on which calendar days do unit capacities change?
WITH c AS (SELECT period, capacity_mw - lag(capacity_mw) OVER (PARTITION BY facility_id, generator_id ORDER BY period) AS delta
           FROM fact_generator_outage)
SELECT strftime(period, '%m-%d') AS month_day, count(*) AS capacity_changes FROM c WHERE delta <> 0 GROUP BY 1 ORDER BY 2 DESC LIMIT 5
;
-- A5. Fleet capacity across the last four switch dates
WITH steps AS (SELECT period, capacity_mw, units_reporting,
                      round(capacity_mw - lag(capacity_mw) OVER (ORDER BY period), 1) AS change_vs_previous_day_mw
               FROM metric_fleet_offline_daily WHERE has_data)
SELECT * FROM steps
WHERE period IN (DATE '2025-04-01', DATE '2025-10-01', DATE '2026-04-01', DATE '2026-10-01')
ORDER BY period
;
-- A6. response.total on the facility route (from the connector's run log, not from the model):
--     see data/_meta/runs.jsonl, fields fetched vs reportedTotal, and
--     backend/src/test/resources/eia/recorded/facility_2024-03-01.json (total "93", 54 rows).
SELECT (SELECT count(*) FROM raw_facility WHERE period = DATE '2024-03-01') AS facility_rows_2024_03_01,
       (SELECT count(*) FROM raw_generator WHERE period = DATE '2024-03-01') AS generator_rows_2024_03_01
;
-- Summary of every automated check on the current data
SELECT check_id, severity, count(*) AS findings FROM dq_issues GROUP BY 1, 2 ORDER BY 2, 1
