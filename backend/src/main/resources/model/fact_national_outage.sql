-- Grain: one row per period, as published by the national route.
SELECT period,
       capacity_mw,
       outage_mw,
       CASE WHEN capacity_mw > 0 THEN round(100 * outage_mw / capacity_mw, 4) END AS outage_pct,
       percent_outage AS percent_outage_reported
FROM raw_national
ORDER BY period
