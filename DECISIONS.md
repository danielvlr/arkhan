# Decisions

For each question the brief leaves open: the choice, one alternative rejected, and the reason.
Questions about the backend (refresh mode, SQL support, table discovery) are answered when
Part 3 is built.

## 1. Natural key for each grain

- **Choice:** national `period`; facility `(period, facility_id)`; generator
  `(period, facility_id, generator_id)`.
- **Rejected:** `(period, generator_id)` for the generator grain.
- **Reason:** `generator_id` only takes the values 1 to 4 and repeats across the 66 facilities,
  so it identifies nothing on its own. The keys were confirmed on the real data: no duplicates
  in 1,165,606 rows. `facility_name` is deliberately not part of any key: it is a label that
  EIA could change, and the id is what the routes join on.

## 2. What "kept current" means (US-01)

- **Choice:** after a refresh, the local data holds every day EIA has published up to its
  latest `period`, and any value EIA changed in the last 30 days has been picked up. A refresh
  reads from (latest stored period minus 30 days) to the latest available period, upserts by
  natural key, and then rebuilds the model. The refresh is triggered on demand (CLI now, Admin
  action in Part 3); nothing runs on a timer.
- **Rejected:** fetching only days after the stored watermark.
- **Reason:** append-only would never see a revision or a late backfill, and the data has a hole
  that may be filled later (2026-11-26). Thirty days of all three routes is about 4,500 rows
  and a few seconds, so the lookback is cheap insurance. A scheduler was left out because the
  source publishes once a day and the brief asks for an Admin-triggered refresh; adding a
  timer is a deployment decision, not a code one.
- **Limit:** a revision older than 30 days is only picked up by `--full`.

## 3. A generator whose facility is missing, or whose values do not add up

- **Choice:** keep both sides exactly as published and report the difference. The generator
  grain is the source of truth for aggregates, so an orphan generator still counts toward the
  fleet. `dim_facility` is built from both routes, so the orphan still has a facility row
  (`in_facility_route = false`). `fact_facility_outage` carries the generator sums and
  `capacity_gap_mw` / `outage_gap_mw` beside the published values. `dq_issues` raises
  `generator_without_facility`, `facility_sum_mismatch` and `fleet_total_mismatch` as errors.
- **Rejected:** dropping orphans, or overwriting the facility value with the generator sum.
- **Reason:** US-07 asks to know where the grains disagree and why. Either "fix" would make the
  grains agree by destroying the evidence. In the real data neither case occurs (0 orphans,
  0 mismatches in 440,154 facility-days), so the behaviour is proven with planted data in
  `ModelBuilderTest`, not assumed.

## 4. Refresh: synchronous or asynchronous

_Part 3._

## 5. SQL supported and rejected

_Part 3._

## 6. Finding every table a query touches

_Part 3._

## 7. Own decision: the model is rebuilt in full, never updated in place

- **Choice:** every dataset in `data/model/` is one SELECT over the raw Parquet, recomputed
  from scratch after each load and swapped in only when all eight have built.
- **Rejected:** incremental model updates (only recompute the days that changed).
- **Reason:** several columns depend on a unit's whole history: the full-outage streak,
  `days_absent`, first and last period. An incremental update would need its own logic for
  each, and its own bugs. A full rebuild is about a second of query time for 1.1 million rows,
  and makes "the model disagrees with raw" impossible by construction. This stops being right
  somewhere around a hundred times the volume; the raw layer is already partitioned by year so
  that a windowed rebuild is possible when that day comes.

## 8. Own decision: never use EIA's `percentOutage` in a calculation

- **Choice:** every percentage in the model is recomputed from megawatts at the grain being
  shown. EIA's value is kept as `percent_outage_reported`.
- **Rejected:** using the published percentage, which is simpler and "official".
- **Reason:** it is rounded to two decimals, it is not additive across grains (Millstone,
  2015-10-04: facility 41.05%, average of its units 50%), and in one case it contradicts its own
  row (Indian Point 2, March 2020: capacity 0, outage 0, up to 11%).

## 9. Own decision: do not trust `response.total` for pagination

- **Choice:** a read ends at the first short page; when the row count differs from `total`, one
  extra request must come back empty.
- **Rejected:** reading until `total` rows have arrived, which is what the documentation
  implies and what the first version did.
- **Reason:** on the facility route `total` is the generator route's count (54 rows delivered,
  93 reported, for 2024-03-01). Every facility extract would have ended in an error.

## 10. Own decision: partition raw data by year

- **Choice:** `data/raw/<route>/year=YYYY/data.parquet`.
- **Rejected:** one file per route (the first version) and monthly partitions.
- **Reason:** a merge rewrites the file it touches. With one file per route the daily refresh
  rewrote the whole history; with yearly partitions it rewrites one year. Monthly would be
  about 240 files of a few KB per route, more files to open than data to read. Queries are
  mostly by date range, so the same layout lets DuckDB skip years.
