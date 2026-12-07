-- One row per calendar day: the fleet total according to each of the three grains, the largest
-- absolute difference between any two of them, and a status.
--   match      all three grains present and within 0.05 MW (half of the 0.1 MW the source rounds to)
--   mismatch   all three present, some total differs by more than that
--   incomplete at least one grain has no rows for the day (all three absent = EIA published nothing)
WITH calendar AS (
    SELECT unnest(generate_series(
               (SELECT min(period) FROM fact_national_outage),
               (SELECT max(period) FROM fact_national_outage),
               INTERVAL 1 DAY))::DATE AS period
),
g AS (SELECT period, sum(capacity_mw) AS capacity_mw, sum(outage_mw) AS outage_mw, count(*) AS n,
             count(DISTINCT facility_id) AS facilities FROM fact_generator_outage GROUP BY period),
f AS (SELECT period, sum(capacity_mw) AS capacity_mw, sum(outage_mw) AS outage_mw, count(*) AS n
      FROM fact_facility_outage GROUP BY period),
joined AS (
    SELECT c.period,
           n.capacity_mw AS national_capacity_mw, f.capacity_mw AS facility_capacity_mw, g.capacity_mw AS generator_capacity_mw,
           n.outage_mw AS national_outage_mw, f.outage_mw AS facility_outage_mw, g.outage_mw AS generator_outage_mw,
           f.n AS facility_rows, g.facilities AS facilities_in_generator_route, g.n AS generator_rows,
           n.period IS NOT NULL AS has_national, f.period IS NOT NULL AS has_facility, g.period IS NOT NULL AS has_generator
    FROM calendar c
    LEFT JOIN fact_national_outage n USING (period)
    LEFT JOIN f USING (period)
    LEFT JOIN g USING (period)
),
gaps AS (
    SELECT *,
           greatest(abs(national_capacity_mw - facility_capacity_mw), abs(national_capacity_mw - generator_capacity_mw),
                    abs(facility_capacity_mw - generator_capacity_mw)) AS max_capacity_gap_mw,
           greatest(abs(national_outage_mw - facility_outage_mw), abs(national_outage_mw - generator_outage_mw),
                    abs(facility_outage_mw - generator_outage_mw)) AS max_outage_gap_mw
    FROM joined
)
SELECT period,
       CASE WHEN NOT (has_national AND has_facility AND has_generator) THEN 'incomplete'
            WHEN max_capacity_gap_mw > 0.05 OR max_outage_gap_mw > 0.05
                 OR facility_rows <> facilities_in_generator_route THEN 'mismatch'
            ELSE 'match' END AS status,
       has_national, has_facility, has_generator,
       round(national_capacity_mw, 3) AS national_capacity_mw,
       round(facility_capacity_mw, 3) AS facility_capacity_mw,
       round(generator_capacity_mw, 3) AS generator_capacity_mw,
       round(national_outage_mw, 3) AS national_outage_mw,
       round(facility_outage_mw, 3) AS facility_outage_mw,
       round(generator_outage_mw, 3) AS generator_outage_mw,
       round(max_capacity_gap_mw, 3) AS max_capacity_gap_mw,
       round(max_outage_gap_mw, 3) AS max_outage_gap_mw,
       facility_rows::INTEGER AS facility_rows,
       facilities_in_generator_route::INTEGER AS facilities_in_generator_route,
       generator_rows::INTEGER AS generator_rows
FROM gaps
ORDER BY period
