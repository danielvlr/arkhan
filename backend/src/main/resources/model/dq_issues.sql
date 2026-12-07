-- Automated data-quality checks, re-evaluated on every model build. One row per finding.
-- severity: error = the grains contradict each other or a value is impossible;
--           warning = the data is usable but will mislead if read naively;
--           info = a change in the fleet worth knowing about.
-- Each check exists because the condition was either found in the real data or is the failure
-- the model's design assumes cannot happen (orphans, sums that do not add up).

-- A calendar day with no publication at all (found: 2026-11-26).
SELECT 'missing_day' AS check_id, 'warning' AS severity, period, period AS period_end,
       NULL::VARCHAR AS facility_id, NULL::VARCHAR AS generator_id,
       'no rows in any grain for this day' AS detail
FROM dq_reconciliation_daily
WHERE NOT has_national AND NOT has_facility AND NOT has_generator

UNION ALL
-- A day present in some grains but not others.
SELECT 'grain_missing_for_day', 'error', period, period, NULL, NULL,
       'national=' || has_national || ' facility=' || has_facility || ' generator=' || has_generator
FROM dq_reconciliation_daily
WHERE status = 'incomplete' AND (has_national OR has_facility OR has_generator)

UNION ALL
-- Fleet totals differ between grains.
SELECT 'fleet_total_mismatch', 'error', period, period, NULL, NULL,
       'capacity gap ' || max_capacity_gap_mw || ' MW, outage gap ' || max_outage_gap_mw || ' MW, facility rows '
           || facility_rows || ' vs ' || facilities_in_generator_route || ' facilities in generator route'
FROM dq_reconciliation_daily
WHERE status = 'mismatch'

UNION ALL
-- A generator whose facility has no row in the facility route that day.
SELECT 'generator_without_facility', 'error', g.period, g.period, g.facility_id, g.generator_id,
       'generator row with ' || g.capacity_mw || ' MW has no facility row'
FROM fact_generator_outage g
ANTI JOIN fact_facility_outage f USING (period, facility_id)

UNION ALL
-- A facility row with no generator rows that day.
SELECT 'facility_without_generators', 'error', period, period, facility_id, NULL,
       'facility row with ' || capacity_mw || ' MW has no generator rows'
FROM fact_facility_outage
WHERE generators_reporting = 0

UNION ALL
-- A facility whose generators do not add up to it.
SELECT 'facility_sum_mismatch', 'error', period, period, facility_id, NULL,
       'facility minus generators: capacity ' || capacity_gap_mw || ' MW, outage ' || outage_gap_mw || ' MW'
FROM fact_facility_outage
WHERE abs(capacity_gap_mw) > 0.05 OR abs(outage_gap_mw) > 0.05

UNION ALL
-- Outage larger than capacity.
SELECT 'outage_above_capacity', 'error', period, period, facility_id, generator_id,
       'outage ' || outage_mw || ' MW > capacity ' || capacity_mw || ' MW'
FROM fact_generator_outage
WHERE outage_mw > capacity_mw

UNION ALL
-- Listed with zero capacity (found: Indian Point 2, 2020-01-01..2020-03-31). One row per run of days.
SELECT 'zero_capacity', 'warning', min(period), max(period), facility_id, generator_id,
       count(*) || ' days listed with 0 MW capacity'
FROM (SELECT *, period - (row_number() OVER (PARTITION BY facility_id, generator_id ORDER BY period))::INTEGER AS island
      FROM fact_generator_outage WHERE capacity_mw = 0)
GROUP BY facility_id, generator_id, island

UNION ALL
-- EIA's percentOutage is not what outage / capacity gives (found: same Indian Point 2 rows).
SELECT 'percent_not_derivable', 'warning', min(period), max(period), facility_id, generator_id,
       count(*) || ' days; reported percentOutage up to ' || max(percent_outage_reported)
           || ' where outage/capacity gives ' || coalesce(max(outage_pct)::VARCHAR, 'no value')
FROM fact_generator_outage
WHERE (outage_pct IS NULL AND percent_outage_reported <> 0)
   OR abs(percent_outage_reported - outage_pct) > 0.006
GROUP BY facility_id, generator_id

UNION ALL
-- A unit absent from the publication between its first and last day (found: River Bend, 564 days).
-- One row per gap, ignoring days nobody was published.
SELECT 'unit_absent', 'warning', gap_start, gap_end, facility_id, generator_id,
       published_days_missed || ' published days without this unit'
FROM (
    SELECT facility_id, generator_id,
           (period + 1)::DATE AS gap_start,
           (next_period - 1)::DATE AS gap_end,
           (SELECT count(*) FROM fact_national_outage n WHERE n.period > u.period AND n.period < u.next_period)
               AS published_days_missed
    FROM (SELECT facility_id, generator_id, period,
                 lead(period) OVER (PARTITION BY facility_id, generator_id ORDER BY period) AS next_period
          FROM fact_generator_outage) u
    WHERE next_period > period + 1
)
WHERE published_days_missed > 0

UNION ALL
-- At 100% outage for a year or more of reported days (found: Crystal River 3, 1,193 days).
-- These units inflate the fleet's offline share until EIA stops listing them.
SELECT 'long_full_outage', 'warning', min(period), max(period), facility_id, generator_id,
       max(full_outage_streak_days) || ' consecutive reported days at 100% outage'
FROM (SELECT *,
             -- running count of streak starts = an id for each streak; dates cannot be used because
             -- a streak may span a day nobody was published
             count(*) FILTER (WHERE full_outage_streak_days = 1)
                 OVER (PARTITION BY facility_id, generator_id ORDER BY period) AS streak_no
      FROM fact_generator_outage WHERE is_full_outage)
GROUP BY facility_id, generator_id, streak_no
HAVING max(full_outage_streak_days) >= 365

UNION ALL
-- A unit that EIA stopped listing. Fleet capacity drops on the next day.
SELECT 'unit_delisted', 'info', last_period, last_period, facility_id, generator_id,
       'last listed with ' || latest_capacity_mw || ' MW'
FROM dim_generator
WHERE NOT is_active

UNION ALL
-- A unit first listed after the start of the series.
SELECT 'unit_added', 'info', first_period, first_period, facility_id, generator_id,
       'first listed with ' || max_capacity_mw || ' MW max capacity'
FROM dim_generator
WHERE first_period > (SELECT min(period) FROM fact_national_outage)

ORDER BY period, check_id, facility_id, generator_id
