-- US-08: share of total fleet capacity offline, per day.
--
--   offline_share_pct = 100 * sum(outage_mw) / sum(capacity_mw)
--
-- summed over every generator EIA published for that day. It is a ratio of sums, not an average
-- of unit percentages: a 1,200 MW unit down counts twice as much as a 600 MW one.
--
-- One row per calendar day between the first and last published day. A day EIA did not publish
-- has has_data = FALSE and NULL measures; it is neither dropped nor interpolated.
--
-- Three things move this number without anything happening at a plant, so they are exposed:
--   * capacity_mw is seasonal (ratings change every 04-01 and 10-01) and changes when EIA adds
--     or removes a unit from the list;
--   * units stay listed at 100% outage long after they stop for good (Crystal River 3: 1,193
--     days). long_outage_capacity_mw is the capacity of units at 100% for 365+ consecutive
--     reported days, and offline_share_excl_long_outage_pct removes them from both sides;
--   * units_reporting shows when a unit is simply missing from the publication that day.
--
-- Source is the generator grain. national_route_pct and the *_gap_vs_national_mw columns show
-- the national route's own figures for comparison; if the generator grain has no rows for a day
-- that the national route has, the national figures are used and source says so.
WITH calendar AS (
    SELECT unnest(generate_series(
               (SELECT min(period) FROM fact_national_outage),
               (SELECT max(period) FROM fact_national_outage),
               INTERVAL 1 DAY))::DATE AS period
),
fleet AS (
    SELECT period,
           sum(capacity_mw) AS capacity_mw,
           sum(outage_mw) AS outage_mw,
           count(*) AS units_reporting,
           count(*) FILTER (WHERE is_full_outage) AS units_fully_offline,
           coalesce(sum(capacity_mw) FILTER (WHERE full_outage_streak_days >= 365), 0) AS long_outage_capacity_mw
    FROM fact_generator_outage
    GROUP BY period
),
merged AS (
    SELECT c.period,
           f.period IS NOT NULL OR n.period IS NOT NULL AS has_data,
           CASE WHEN f.period IS NOT NULL THEN 'generator' WHEN n.period IS NOT NULL THEN 'national' END AS source,
           coalesce(f.capacity_mw, n.capacity_mw) AS capacity_mw,
           coalesce(f.outage_mw, n.outage_mw) AS outage_mw,
           f.units_reporting,
           f.units_fully_offline,
           f.long_outage_capacity_mw,
           n.outage_pct AS national_route_pct,
           f.capacity_mw - n.capacity_mw AS capacity_gap_vs_national_mw,
           f.outage_mw - n.outage_mw AS outage_gap_vs_national_mw
    FROM calendar c
    LEFT JOIN fleet f USING (period)
    LEFT JOIN fact_national_outage n USING (period)
)
SELECT period,
       has_data,
       source,
       round(capacity_mw, 3) AS capacity_mw,
       round(outage_mw, 3) AS outage_mw,
       round(100 * outage_mw / nullif(capacity_mw, 0), 4) AS offline_share_pct,
       units_reporting::INTEGER AS units_reporting,
       units_fully_offline::INTEGER AS units_fully_offline,
       round(long_outage_capacity_mw, 3) AS long_outage_capacity_mw,
       round(100 * (outage_mw - long_outage_capacity_mw) / nullif(capacity_mw - long_outage_capacity_mw, 0), 4)
           AS offline_share_excl_long_outage_pct,
       national_route_pct,
       round(capacity_gap_vs_national_mw, 3) AS capacity_gap_vs_national_mw,
       round(outage_gap_vs_national_mw, 3) AS outage_gap_vs_national_mw
FROM merged
ORDER BY period
