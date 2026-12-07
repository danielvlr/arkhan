-- One row per (facility_id, generator_id). generator_id alone is not unique: it is "1".."4"
-- and repeats across facilities.
--
-- days_absent = days the fleet was published, between this unit's first and last row, on which
-- this unit had no row. On those days it is missing from all three grains, so fleet capacity
-- silently shrinks (River Bend Station: 564 such days).
WITH published AS (SELECT DISTINCT period FROM raw_generator),
units AS (
    SELECT facility_id, generator_id,
           min(period) AS first_period,
           max(period) AS last_period,
           count(*) AS days_reported,
           arg_max(capacity_mw, period) AS latest_capacity_mw,
           max(capacity_mw) AS max_capacity_mw
    FROM raw_generator
    GROUP BY facility_id, generator_id
)
SELECT u.facility_id,
       u.generator_id,
       u.first_period,
       u.last_period,
       u.days_reported::INTEGER AS days_reported,
       ((SELECT count(*) FROM published p WHERE p.period BETWEEN u.first_period AND u.last_period)
            - u.days_reported)::INTEGER AS days_absent,
       u.latest_capacity_mw,
       u.max_capacity_mw,
       u.last_period = (SELECT max(period) FROM published) AS is_active
FROM units u
ORDER BY u.facility_id, u.generator_id
