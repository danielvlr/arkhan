-- Grain: one row per (period, facility_id), as published by the facility route.
--
-- The generator-grain totals for the same facility and day sit beside the published values, and
-- the *_gap_mw columns are published minus generators. When a facility has no generator rows
-- that day the generator columns are NULL. Nothing is "fixed": if the two grains ever disagree
-- the analyst sees both numbers and the size of the gap (US-07).
WITH generators AS (
    SELECT period, facility_id,
           count(*) AS generators_reporting,
           sum(capacity_mw) AS generator_capacity_mw,
           sum(outage_mw) AS generator_outage_mw
    FROM raw_generator
    GROUP BY period, facility_id
)
SELECT f.period,
       f.facility_id,
       f.capacity_mw,
       f.outage_mw,
       CASE WHEN f.capacity_mw > 0 THEN round(100 * f.outage_mw / f.capacity_mw, 4) END AS outage_pct,
       f.percent_outage AS percent_outage_reported,
       coalesce(g.generators_reporting, 0)::INTEGER AS generators_reporting,
       round(g.generator_capacity_mw, 3) AS generator_capacity_mw,
       round(g.generator_outage_mw, 3) AS generator_outage_mw,
       round(f.capacity_mw - g.generator_capacity_mw, 3) AS capacity_gap_mw,
       round(f.outage_mw - g.generator_outage_mw, 3) AS outage_gap_mw
FROM raw_facility f
LEFT JOIN generators g USING (period, facility_id)
ORDER BY f.period, f.facility_id
