# Findings

Everything here comes from the data loaded on 2026-12-07 (2007-01-01 to 2026-12-07:
7,280 national rows, 440,154 facility rows, 718,172 generator rows).

To reproduce, load the data and run the two query files:

```
cd backend
./mvnw -q compile exec:java                                    # load + build the model
./mvnw -q exec:java -Dexec.mainClass=io.outageexplorer.tools.SqlCli -Dexec.args=../findings/01_reconciliation.sql
./mvnw -q exec:java -Dexec.mainClass=io.outageexplorer.tools.SqlCli -Dexec.args=../findings/02_anomalies.sql
```

Labels such as R1 or A3 below match the headings the queries print. Numbers will move as EIA
publishes new days.

## 1. Reconciliation of the three grains

**Window: 2015-10-01 to 2015-12-31 (92 days).** Chosen because it is the messiest stretch in the
history for *which units are listed* (see anomaly A2), so it is where a mismatch between grains
was most likely.

**Result: on megawatts, the three grains do not disagree. Not on any of the 92 days, and not on
any of the 7,280 published days.**

| Check | Result |
|---|---|
| R1. Days where national, sum of facilities and sum of generators are within 0.05 MW | 92 of 92 |
| R2. Facility-days where the facility equals the sum of its generators | 5,669 of 5,669 |
| R2. Facility-days with no generator rows, or generators with no facility row | 0 |
| R3. Largest raw difference between any two grains in the window | 3.6e-12 MW (floating-point noise) |
| R4. Whole history: days that match / do not match / are incomplete | 7,280 / 0 / 1 |

**Why they match:** the three routes behave as three aggregations of one underlying table.
A unit that is missing from the generator route on a given day is missing from its facility and
from the national total on the same day, so the sums always close. The one incomplete day
(2026-11-26) is missing from all three routes alike.

That is a finding in itself, and it changes what "reconciliation" is for in this product. It is
not a repair step, because there is nothing to repair. It is an automated check
(`dq_reconciliation_daily`, `dq_issues`) that would fire the day this stops being true.

**Where the grains do differ.** Agreement on megawatts does not make the grains interchangeable.
Three differences would mislead an analyst who assumed it did:

1. **Percentages are not additive (R5).** A facility's `percentOutage` is its outage over its
   capacity, not the average of its units' percentages. In the window, 801 of 3,154
   multi-unit facility-days differ, by up to 8.95 points. Example: Millstone, 2015-10-04.
   Unit 2 (859.0 MW) is 100% out, unit 3 (1,233.6 MW) is 0% out. The facility route says
   41.05%; the average of the two units is 50%. Both are "right"; they answer different
   questions. The model recomputes every percentage from megawatts at the grain being shown and
   never averages percentages.

2. **The set of units changes from day to day (R6).** Between 2015-10-29 and 2015-11-03 every
   day lists 99 units, but not the same 99: national capacity alternates between 101,198.4 MW
   and 101,001.4 MW as River Bend Station (weekdays) and Watts Bar 2 (other days) swap places.
   The grains agree with each other on every one of those days, and all three are incomplete
   in the same way. Details in A2.

3. **`response.total` (A6).** On the facility route the API's row count is the generator
   route's count. For 2024-03-01 it returns 54 rows and says `total` = 93. A client that
   compares row counts between the grains using `total` would conclude the facility route has
   as many rows as the generator route.

## 2. Anomalies

### A1. A day with no data in any grain

- **Example:** 2026-11-26 (a Thursday). No row in the national, facility or generator route.
  2026-11-25 shows 9,149.48 MW offline (9.14%); 2026-11-27 shows 7,414.09 MW (7.41%).
- **Size:** 1 day in 7,281.
- **Handling:** `metric_fleet_offline_daily` has one row per calendar day. The missing day is
  kept with `has_data = false` and NULL measures. It is not dropped (a chart would silently
  join the two neighbours) and not interpolated (the product would be inventing a number).
  `dq_issues` reports it as `missing_day`. The incremental load re-reads the last 30 days on
  every run, so if EIA backfills the day it will appear.

### A2. Units that disappear from the publication and come back

- **Example:** River Bend Station (facility 6462, generator 1) has no row on 564 published days
  between 2013 and 2019. In 2015 it is listed on only 218 days, of which 4 are weekend days:
  it is reported on weekdays and missing on almost every weekend. In the week of 2015-06-04, national
  capacity is 98,672.0 MW on Thursday, 97,704.5 MW Friday to Sunday, and 98,672.0 MW again on
  Monday. Nothing happened at the plant; 967.5 MW left the denominator for three days.
- **Related:** from 2015-10-27 to 2016-02-29 (126 days), exactly one of River Bend Station and
  Watts Bar 2 is listed on every day: Watts Bar 2 on 85 days, River Bend on 41, never both and
  never neither. That pattern is what two units sharing one slot in the source would look
  like. The data cannot confirm the cause, so the product does not guess at it.
- **Others:** Palisades is absent for 1,196 published days (2022-06-01 to 2025-09-08). Vogtle 3
  is absent for 181 days and Vogtle 4 for 91 days after first being listed.
- **Handling:** rows are not invented for absent days. `dim_generator.days_absent` gives the
  total per unit, `dq_issues` has one `unit_absent` row per gap (99 gaps), and the metric
  exposes `units_reporting` beside `capacity_mw` so a step in capacity can be told apart from a
  step in outages.

### A3. Units stay listed long after they stop, and leave the list at month ends

- **Example:** Crystal River 3 (877 MW) is listed at 100% outage for 1,193 consecutive days,
  2009-09-26 to 2012-12-31. On 2012-12-31 it is delisted together with San Onofre 2 and 3 (at
  100% for 357 and 335 days) and Kewaunee. Overnight fleet capacity falls from 104,182.0 to
  99,613.7 MW (3,601 MW of it from those four units) and the offline share from 11.02% to
  6.82%, although three of the four had not produced anything for about a year or more.
- **The other direction:** 7 of the 12 delisted units were still producing on their last listed
  day (for example Pilgrim, last listed 2019-04-30 with 0 MW offline). Every one of the
  12 leaves on the last day of a month. So a unit's last row is the date EIA's list changed,
  not the date the unit stopped.
- **Now:** Palisades has been listed at 100% outage since it reappeared on 2025-09-09. It is
  815.6 MW of the 7,476 MW offline on 2026-12-07.
- **Handling:** `fact_generator_outage.full_outage_streak_days` counts consecutive reported
  days at 100%. The metric publishes two shares: `offline_share_pct` (everything EIA lists, and
  equal to EIA's own national figure) and `offline_share_excl_long_outage_pct`, which removes
  units at 100% for 365 or more reported days from both outage and capacity. On 2012-12-31
  that is 11.02% against 9.85%; on 2026-12-07, 7.47% against 6.71%. The 365-day threshold is a
  judgement call, stated in the metric's definition. `dq_issues` lists each streak
  (`long_full_outage`, 4 found) and each delisting (`unit_delisted`, 12).

### A4. A percentage that cannot come from its own row

- **Example:** Indian Point 2 (facility 2497) has `capacity` = 0 and `outage` = 0 on all 91 days
  from 2020-01-01 to 2020-03-31. On the first 77 of them `percentOutage` is 0. From 2020-03-18
  it rises in whole numbers, reaching 11 on 2020-03-31. 0 divided by 0 is not 11.
- **Handling:** the model never uses EIA's `percentOutage` in a calculation. `outage_pct` is
  recomputed from megawatts and is NULL when capacity is 0. The reported value is kept as
  `percent_outage_reported` so the discrepancy stays visible. `dq_issues` raises
  `zero_capacity` and `percent_not_derivable`. Everywhere else in the 718,172 generator rows
  the reported percentage equals outage/capacity rounded to two decimals.

### A5. Capacity is seasonal

- **Example:** unit capacities change on 04-01 (1,549 changes across the history) and on 10-01
  (1,547), and to a lesser extent on 01-01 (460). The next most common day has 8. Fleet capacity goes from 100,056.7 MW to
  97,620.5 MW on 2026-04-01 and back to 100,056.7 MW on 2026-10-01, with 95 units listed on
  both sides.
- **Why it matters:** the same megawatts offline are a larger share in summer than in winter.
  2,436 MW is about 2.4% of the denominator.
- **Handling:** nothing is normalised; the seasonal rating is the capacity EIA reports for that
  day. The metric always shows `capacity_mw` and `outage_mw` beside the share, and the metric
  definition says the denominator is seasonal.

### A6. `response.total` is wrong on the facility route

- **Example:** the facility route for 2024-03-01 returns 54 rows with `total` = "93". 93 is the
  number of generator rows for that day. Over the full history the facility route reported
  718,172 and delivered 440,154.
- **Handling:** the connector does not use `total` to decide when to stop. It reads until a
  short page and, when the count disagrees with `total`, confirms the end with one more request
  that must come back empty. Both numbers are stored per run in `data/_meta/runs.jsonl`
  (`fetched`, `reportedTotal`). The recorded response is a test fixture:
  `backend/src/test/resources/eia/recorded/facility_2024-03-01.json`.

## 3. What was looked for and not found

Stated so that "no finding" is not mistaken for "not checked". On the data as loaded:

- No duplicate natural keys in any route.
- No row with outage greater than capacity, and no negative value.
- No facility id with two names, and no name with two ids.
- No generator without a facility row on the same day, and no facility without generators.
- No row rejected by validation in 1,165,606 fetched.

Each of these has an automated check or a test with planted data, because the model's design
depends on them staying true.
