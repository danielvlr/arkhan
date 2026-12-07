-- One row per facility_id seen in either the facility or the generator route, so a generator
-- always has a facility to point to even if the facility route never listed it.
-- facility_name is the most recent name published for the id.
WITH seen AS (
    SELECT period, facility_id, facility_name, TRUE AS from_facility, FALSE AS from_generator FROM raw_facility
    UNION ALL
    SELECT period, facility_id, facility_name, FALSE, TRUE FROM raw_generator
),
generators AS (
    SELECT facility_id, count(DISTINCT generator_id) AS generator_count FROM raw_generator GROUP BY facility_id
)
SELECT s.facility_id,
       arg_max(s.facility_name, s.period) AS facility_name,
       min(s.period) AS first_period,
       max(s.period) AS last_period,
       count(DISTINCT s.period)::INTEGER AS days_reported,
       coalesce(any_value(g.generator_count), 0)::INTEGER AS generator_count,
       bool_or(s.from_facility) AS in_facility_route,
       bool_or(s.from_generator) AS in_generator_route,
       max(s.period) = (SELECT max(period) FROM seen) AS is_active
FROM seen s
LEFT JOIN generators g USING (facility_id)
GROUP BY s.facility_id
ORDER BY s.facility_id
