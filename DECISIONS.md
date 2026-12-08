# Decisions

For each question the brief leaves open: the choice, one alternative rejected, and the reason.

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

- **Choice:** asynchronous. `POST /api/refresh` answers 202 with a job; the client polls
  `GET /api/refresh/{id}` until the status is SUCCEEDED, PARTIAL or FAILED. One refresh at a
  time; a second request while one runs gets 409.
- **Rejected:** a synchronous request that returns when the refresh is done.
- **Reason:** measured durations are about 10 to 30 seconds for the daily increment and about
  two minutes for the full history, all of it waiting on a third party that retries with
  backoff. A synchronous call would sit at the edge of every proxy and browser timeout, and an
  Admin who lost the connection would not know whether it worked (US-06). A second request is
  refused rather than queued because it would repeat the same work.
- **Limit:** jobs are kept in memory (the last 20) and are lost on restart. What each load did
  is durable in `data/_meta/runs.jsonl`. With more than one instance of the service this would
  need a shared job store; the connector's file lock already stops two loads overlapping.

## 5. SQL supported and rejected

- **Supported:** one `SELECT` statement per request, over the catalog datasets the user may
  read. Joins, aggregates, window functions, CTEs (including recursive), subqueries anywhere,
  set operations. Results are capped at 1,000 rows (`truncated: true` when cut) and a query is
  cancelled after 15 seconds.
- **Rejected:**
  - anything that is not a SELECT (INSERT, UPDATE, DELETE, DDL, COPY, ATTACH, INSTALL, SET,
    PRAGMA, transactions) and more than one statement per request;
  - table functions (`read_parquet`, `read_csv`, `duckdb_tables()`, `range`...), `SHOW`,
    `DESCRIBE` and `PIVOT`;
  - schema- or database-qualified names (`information_schema.tables`, `other.main.t`);
  - a CTE named like a dataset;
  - a short list of scalar functions that look outside the data (`getenv`, `current_setting`).
- **Rejected alternative:** a keyword blocklist over the SQL text ("reject if it contains
  DROP").
- **Reason:** a blocklist has to out-think every spelling of every statement, and gets comments,
  strings and quoting wrong in both directions. Here the rule is positive: the statement must
  parse as a single SELECT, and every FROM node must be of an allowed kind. `PIVOT` and table
  functions are refused not because they are dangerous in themselves but because the allowlist
  is deliberately short: a kind of table reference this code has not been taught to inspect is
  refused, not waved through. `range()` is a casualty of that.

## 6. Finding every table a query touches

- **Choice:** the query is parsed by DuckDB itself (`json_serialize_sql`, with the SQL bound as
  a parameter so it is never executed) and the resulting syntax tree is walked in full. Every
  `BASE_TABLE` node is collected, wherever it is: FROM, JOIN, subqueries in SELECT / WHERE /
  HAVING / ORDER BY / LIMIT, CTE bodies, both sides of a UNION. Each name must then be either
  a CTE defined in the query or a catalog dataset the user may read; otherwise nothing runs.
- **Rejected:** regular expressions over the text, and a separate Java SQL parser.
- **Reason:** the component that decides what a query *means* is the engine that runs it. A
  second parser, or a regex, can disagree with DuckDB about a quoted identifier, a comment, or
  syntax only DuckDB has (`FROM t` without SELECT, a file name in FROM), and every
  disagreement is a hole. Using the engine's own parser removes the gap.
- **What if the walk misses something?** It is not the only barrier. Each role runs its queries
  in its own in-memory DuckDB database that contains only the datasets that role may read,
  with external access switched off and the configuration locked. A Viewer query that somehow
  reached execution naming `dim_facility` would fail with "table does not exist", because in
  the Viewer's database it does not. This was tested by deleting the table check from
  `QueryService` and running the Viewer tests: 20 fail on the error code, none returns a row.
- **CTE shadowing:** a CTE may not take a dataset's name. Otherwise deciding whether a
  reference means the CTE or the dataset would require re-implementing SQL scoping rules, and
  getting them wrong in the permissive direction would be a bypass.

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

## 11. Own decision: access is granted by what a dataset contains, not by its name

- **Choice:** every dataset in `catalog.json` is classified `NATIONAL` or `DETAIL`. A role is
  cleared for classifications (Viewer: NATIONAL; Analyst and Admin: both). `AccessPolicy` is
  the only class that knows this, and catalog, preview, SQL, refresh and the query sandboxes
  all ask it.
- **Rejected:** a list of dataset names per role, or `@PreAuthorize` annotations on controllers.
- **Reason:** the Viewer rule in the brief is about content ("never facility- or
  generator-level detail"), so the model should say which datasets have that content. A new
  dataset is then covered the moment it is classified, and one without a classification stops
  the application at startup instead of defaulting to visible. Annotations on controllers
  would protect URLs; the SQL endpoint is one URL that can reach every dataset, so the check
  has to sit next to the data access.
- **Consequence:** `dq_reconciliation_daily` holds only fleet totals but is classified DETAIL,
  because it exists to compare facility and generator sums. The Viewer gets two datasets.

## 12. Own decision: queries run on an in-memory copy, not on the Parquet files

- **Choice:** at startup and after each refresh the model is loaded into in-memory DuckDB
  databases, one per distinct set of readable datasets.
- **Rejected:** views over `read_parquet(...)`.
- **Reason:** with the data in memory, external access can be switched off completely, so no
  query can open a file. Views over Parquet would need file access left on and a rule about
  which paths are allowed. It also means the files are not held open, so a refresh can replace
  them (Windows refuses to rename over an open file). The cost is memory (one full copy
  of 1.2 million rows, plus the Viewer's two small datasets; roles with the same access share
  a database) and a load at startup. I did not measure the footprint. Neither cost holds at a
  hundred times the volume, where the answer would be a sandbox with an allowlisted directory.

## 13. Own decision: ingestion runs over Kafka topics

- **Choice:** the connector publishes one request per (route, year) to a topic; a consumer
  group of workers fetches from EIA in parallel and publishes results to a second topic; one
  loader stores them. Kafka is required to ingest.
- **Rejected:** the in-process thread pool this replaced (windows fetched by a pool, merged by
  the calling thread), and a version where Kafka was optional with an in-memory fallback.
- **Reason:** the topics put a durable, ordered hand-off between "fetch" and "store", so the two
  can fail, be retried and be scaled separately: more workers is a configuration change, and
  they would not have to live in the same process. A single transport, rather than an optional
  one, means one code path to test and reason about.
- **What it costs, stated plainly:** at today's volume (about 240 requests, 1.2 million rows)
  the thread pool was sufficient, and it was faster. Measured against the real EIA API on the
  development machine: the daily incremental refresh took about 8 seconds with the thread
  pool and about 30 with the topics, most of the difference being fixed start-up cost (topics,
  consumers, partition assignment); a full load with the topics had stored 54 of 60 windows
  after two minutes, where the thread pool had finished in under two. The topics also add a
  broker that must be running and failure modes that did not exist before (rebalances,
  redelivery). They are a bet on growth and on separating the stages, not a fix for a measured
  bottleneck.
- **How correctness is kept:** at-least-once delivery with an idempotent sink. Offsets are
  committed after the work; rows are buffered by natural key and stored by upsert; a window is
  stored only if its batches add up to the count announced in its `DONE`; every message carries
  the run id, so leftovers of a dead run are ignored.

## 14. Own decision: three things about Kafka consumers that are easy to get wrong

- **Choice:** workers wait for their partition assignment before any request is published; the
  group uses cooperative rebalancing with a 300 ms heartbeat; a commit refused during a
  rebalance is ignored.
- **Rejected:** the client defaults.
- **Reason:** each came from a failure in testing. With defaults, the first worker to join was
  given every partition and went straight into a slow EIA call; the others could not get
  partitions until it polled again, so "parallel" extraction ran one window at a time. The
  default (eager) rebalance stops every consumer while the group re-forms. And `commitSync`
  throws during a rebalance, which killed the worker until the exception was treated as what
  it is: the message will simply be delivered again.

## 15. Own decision: monitor outcomes, and keep the metrics endpoint closed

- **Choice:** metrics for three questions (is the data fresh and sound, is the refresh working,
  how is the API used and refused), ten alert rules on them, and an in-app status banner.
  `/actuator/prometheus` is opened only by a scrape token, under its own security rule.
- **Rejected:** exposing the metrics endpoint unauthenticated on the API port, and alerting on
  resource usage (CPU, memory) first.
- **Reason:** the failures that matter in this product are silent ones: data that stopped
  updating, a refresh that failed overnight, grains that stopped agreeing. None of them shows
  up as an error to a user, so each has a gauge and an alert. Access denials and failed logins
  are counted because the Viewer rule is the product's main promise and there is no login
  lockout. The endpoint is closed because metric labels reveal usage, and because "internal"
  endpoints published on a public port are a common way in.
- **Limit:** thresholds are guesses until there is real traffic, and the status shown to a
  Viewer deliberately omits data-quality findings, which name facilities.
