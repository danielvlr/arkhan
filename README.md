# Outage Explorer

Explore and query U.S. nuclear outage data from the EIA Open Data API.

Built part by part. Status:

| Part | Status |
|---|---|
| 1. Data connector | done, loaded with real data |
| 2. Data model & verification | not started |
| 3. Backend service | not started |
| 4. Web application | not started |

## Requirements

- JDK 17+ (`java -version`). Maven comes from the wrapper in `backend/`.
- A free EIA API key: https://www.eia.gov/opendata/register.php

## Setup

```
cp .env.example .env      # then put your key in EIA_API_KEY
cd backend
./mvnw test               # Windows: mvnw.cmd test
```

`.env` and `data/` are git-ignored. The key is only ever read from the environment (or `.env`).

## Part 1: Data connector

```
cd backend
./mvnw -q compile exec:java                      # incremental (full on first run)
./mvnw -q compile exec:java -Dexec.args=--full   # re-read the whole history
```

Extracts the three nuclear-outage routes and stores each as Parquet partitioned by year:

```
data/
  raw/national/year=YYYY/data.parquet     key: period
  raw/facility/year=YYYY/data.parquet     key: period, facility_id
  raw/generator/year=YYYY/data.parquet    key: period, facility_id, generator_id
  rejected/<route>/<runId>_<windowStart>.jsonl   rows that failed validation, with the reason
  _meta/runs.jsonl                               one line per run: status, counts, watermark, quality summary
```

Read a route with `read_parquet('data/raw/generator/year=*/data.parquet', hive_partitioning = true)`;
the directory name becomes a `year` column.

Columns: `period DATE`, `facility_id`, `facility_name`, `generator_id` (where the grain has them),
`capacity_mw`, `outage_mw`, `percent_outage` (all `DOUBLE`), plus `_ingested_at` and `_run_id`
of the run that first stored the row's current values.

A full first load is about 240 requests and takes roughly two minutes with the default
parallelism. `--from YYYY-MM-DD` / `--to YYYY-MM-DD` restrict the range.

Loaded on 2026-12-07 (2007-01-01 to 2026-12-07): national 7,280 rows, facility 440,154,
generator 718,172.

### How it works

- **Metadata first**: the route's metadata endpoint gives the available period range and is
  checked for the columns and facets the connector depends on. If one is gone, the route fails
  before any data is read.
- **Windows**: history is split into calendar-year windows, fetched in parallel
  (`EIA_PARALLELISM`, default 4) and merged one at a time, in order.
- **Partitioning by year**: a merge rewrites the file it touches. The daily refresh brings only
  the last few weeks, so it rewrites one year (two in January) instead of the whole history,
  and a query filtered by date can skip the other years. Monthly partitions were rejected:
  about 240 files of a few KB per route, more files to open than data to read.
- **Pagination**: pages of up to 5000 rows (the EIA maximum), sorted by the full natural key so
  offset paging is stable. A read ends at the first short page. `response.total` is recorded but
  **not trusted**: on the facility route it reports the generator row count (2024-03-01: 54 rows
  delivered, `total` = 93). When the two disagree, one extra request confirms the end is real.
- **Incremental**: start date = latest stored `period` minus `EIA_LOOKBACK_DAYS` (default 30).
  The watermark is read from the Parquet file itself, so it cannot drift from the data.
- **Re-run safe**: the merge is an upsert on the natural key and the file is replaced with an
  atomic rename, per partition. Re-running against an unchanged source leaves the files byte-identical
  (checked on the real data with checksums).
- **Validation**: a row needs its key fields (`period`, plus `facility` / `generator` on those
  grains) and `capacity` and `outage` as non-negative numbers in megawatts. `percentOutage` is
  optional because it is derivable. `outage > capacity` is counted but **kept**: hiding it would
  hide a property of the source.
- **Rate limits**: a client-wide gate spaces requests at least `EIA_MIN_REQUEST_INTERVAL_MS`
  apart across all threads; exponential backoff with jitter; `Retry-After` honoured on 429.

### Behaviour on failure

| Situation | What happens | Stored data |
|---|---|---|
| `EIA_API_KEY` missing | Nothing is requested. Exit code 3. | untouched |
| Key rejected (401/403) | Run aborts on the first request; remaining routes are marked skipped. Not retried. Exit code 1. | untouched |
| Network error, timeout, 429, 5xx, truncated body | Retried up to `EIA_MAX_ATTEMPTS` (default 5) with backoff. If it still fails, that route fails at that window; other routes continue. Exit code 2 (partial) or 1 (all failed). | windows merged before the failure are kept |
| Other 4xx (we sent a bad request) | Route fails immediately, not retried. | earlier windows kept |
| A short page that is not the last one, or `total` changing while paging | Window fails: a short read is never stored as if it were complete. | earlier windows kept |
| Metadata no longer lists a column or facet we need | Route fails before reading data. | untouched |
| Some rows invalid, at most `EIA_MAX_REJECT_RATIO` (default 1%) | Invalid rows go to `data/rejected/`, valid rows are loaded, counts are reported. | updated |
| More than `EIA_MAX_REJECT_RATIO` of a window invalid | That window is not stored and the route fails. | earlier windows kept |
| Same key twice in one extract | Last occurrence wins; counted as `duplicateKeys`. | updated |
| Crash while writing | The new file is written beside the old one and renamed over it only when complete. | previous file intact |
| Two runs at once | The second exits with code 4 (file lock on `data/_meta/run.lock`). | untouched |

The API key is sent as a query parameter (EIA requires it), so URLs are redacted in every log
line, exception and run record.

### Known limitations (Part 1)

- A route that fails midway is left covering fewer years than the others until the next run.
  The run record says so (`PARTIAL`, with the failing window), but nothing rolls it back.
- Rows deleted upstream are not deleted locally.
- Pagination tests use small synthetic pages; one real day per route and the three metadata
  responses are recorded from the live API (`backend/src/test/resources/eia/recorded/`).
- Only the three known data columns are read. A new EIA column is ignored, not picked up.
