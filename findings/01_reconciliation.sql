-- R1. Reconciliation window 2015-10-01..2015-12-31 (92 days): status per day
SELECT status, count(*) AS days, max(max_capacity_gap_mw) AS max_capacity_gap_mw, max(max_outage_gap_mw) AS max_outage_gap_mw,
       min(generator_rows) AS min_units, max(generator_rows) AS max_units, min(facility_rows) AS min_facilities, max(facility_rows) AS max_facilities
FROM dq_reconciliation_daily
WHERE period BETWEEN DATE '2015-10-01' AND DATE '2015-12-31'
GROUP BY status
;
-- R2. Same window, facility level: every facility-day against the sum of its generators
SELECT count(*) AS facility_days,
       count(*) FILTER (WHERE abs(capacity_gap_mw) > 0.05 OR abs(outage_gap_mw) > 0.05) AS not_adding_up,
       count(*) FILTER (WHERE generators_reporting = 0) AS without_generators,
       max(abs(capacity_gap_mw)) AS max_capacity_gap_mw, max(abs(outage_gap_mw)) AS max_outage_gap_mw
FROM fact_facility_outage
WHERE period BETWEEN DATE '2015-10-01' AND DATE '2015-12-31'
;
-- R3. Same window, unrounded: largest raw difference between the grains (floating-point noise only)
WITH g AS (SELECT period, sum(capacity_mw) AS c, sum(outage_mw) AS o FROM raw_generator GROUP BY period),
     f AS (SELECT period, sum(capacity_mw) AS c, sum(outage_mw) AS o FROM raw_facility GROUP BY period)
SELECT max(abs(n.capacity_mw - g.c)) AS national_vs_generators_capacity, max(abs(n.outage_mw - g.o)) AS national_vs_generators_outage,
       max(abs(n.capacity_mw - f.c)) AS national_vs_facilities_capacity, max(abs(n.outage_mw - f.o)) AS national_vs_facilities_outage
FROM raw_national n JOIN g USING (period) JOIN f USING (period)
WHERE n.period BETWEEN DATE '2015-10-01' AND DATE '2015-12-31'
;
-- R4. Whole history: status per day
SELECT status, count(*) AS days, min(period) AS first_day, max(period) AS last_day FROM dq_reconciliation_daily GROUP BY status
;
-- R5. Where the grains DO differ, 1: percentages are not additive.
--     Facility percent vs the plain average of its generators' percents, same window.
WITH g AS (SELECT period, facility_id, avg(percent_outage_reported) AS avg_of_unit_pct, count(*) AS units
           FROM fact_generator_outage WHERE period BETWEEN DATE '2015-10-01' AND DATE '2015-12-31' GROUP BY period, facility_id)
SELECT count(*) AS multi_unit_facility_days,
       count(*) FILTER (WHERE abs(f.percent_outage_reported - g.avg_of_unit_pct) > 0.01) AS differ,
       round(max(abs(f.percent_outage_reported - g.avg_of_unit_pct)), 2) AS max_gap_pct_points
FROM fact_facility_outage f JOIN g USING (period, facility_id)
WHERE g.units > 1
;
-- R5 example: the facility-day with the largest gap
WITH g AS (SELECT period, facility_id, avg(percent_outage_reported) AS avg_of_unit_pct, count(*) AS units
           FROM fact_generator_outage WHERE period BETWEEN DATE '2015-10-01' AND DATE '2015-12-31' GROUP BY period, facility_id)
SELECT f.period, d.facility_name, f.capacity_mw, f.outage_mw, f.percent_outage_reported AS facility_pct, round(g.avg_of_unit_pct, 2) AS avg_of_unit_pct
FROM fact_facility_outage f JOIN g USING (period, facility_id) JOIN dim_facility d USING (facility_id)
WHERE g.units > 1
ORDER BY abs(f.percent_outage_reported - g.avg_of_unit_pct) DESC, f.period LIMIT 1
;
SELECT period, generator_id, capacity_mw, outage_mw, percent_outage_reported FROM fact_generator_outage
WHERE (period, facility_id) = (
    SELECT (f.period, f.facility_id) FROM fact_facility_outage f
    JOIN (SELECT period, facility_id, avg(percent_outage_reported) AS a, count(*) AS units FROM fact_generator_outage
          WHERE period BETWEEN DATE '2015-10-01' AND DATE '2015-12-31' GROUP BY period, facility_id) g USING (period, facility_id)
    WHERE g.units > 1 ORDER BY abs(f.percent_outage_reported - g.a) DESC, f.period LIMIT 1)
ORDER BY generator_id
;
-- R6. Where the grains DO differ, 2: the set of units changes from day to day inside the window.
--     Same unit count, different units, different fleet capacity.
SELECT r.period, dayname(r.period) AS weekday, r.generator_rows AS units, r.national_capacity_mw,
       (SELECT count(*) FROM fact_generator_outage g WHERE g.period = r.period AND g.facility_id = '6462') AS river_bend_listed,
       (SELECT count(*) FROM fact_generator_outage g WHERE g.period = r.period AND g.facility_id = '7722' AND g.generator_id = '2') AS watts_bar_2_listed
FROM dq_reconciliation_daily r
WHERE r.period BETWEEN DATE '2015-10-29' AND DATE '2015-11-03'
ORDER BY r.period
