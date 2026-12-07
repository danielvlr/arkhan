-- Grain: one row per (period, facility_id, generator_id). The finest grain EIA publishes and
-- the source of truth for every aggregate in the model.
--
-- outage_pct is recomputed from the MW columns; EIA's own percentOutage is kept beside it as
-- percent_outage_reported because the two can disagree (Indian Point 2, 2020-03: capacity 0,
-- outage 0, percentOutage up to 11).
--
-- full_outage_streak_days counts consecutive reported days at 100% outage, ending on this row.
-- "Consecutive" is over the days this unit was reported, so a day EIA did not publish for
-- anyone does not reset the streak.
WITH base AS (
    SELECT period, facility_id, generator_id, capacity_mw, outage_mw,
           percent_outage AS percent_outage_reported,
           capacity_mw > 0 AND outage_mw >= capacity_mw AS is_full_outage,
           row_number() OVER (PARTITION BY facility_id, generator_id ORDER BY period) AS seq
    FROM raw_generator
),
full_days AS (
    SELECT period, facility_id, generator_id,
           seq - row_number() OVER (PARTITION BY facility_id, generator_id ORDER BY period) AS island
    FROM base
    WHERE is_full_outage
),
streaks AS (
    SELECT period, facility_id, generator_id,
           row_number() OVER (PARTITION BY facility_id, generator_id, island ORDER BY period) AS streak_days
    FROM full_days
)
SELECT b.period,
       b.facility_id,
       b.generator_id,
       b.capacity_mw,
       b.outage_mw,
       CASE WHEN b.capacity_mw > 0 THEN round(100 * b.outage_mw / b.capacity_mw, 4) END AS outage_pct,
       b.percent_outage_reported,
       b.is_full_outage,
       coalesce(s.streak_days, 0)::INTEGER AS full_outage_streak_days
FROM base b
LEFT JOIN streaks s USING (period, facility_id, generator_id)
ORDER BY b.period, b.facility_id, b.generator_id
