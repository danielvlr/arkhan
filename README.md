# Outage Explorer

Explore and query U.S. nuclear outage data from the EIA Open Data API.

Built part by part. Status:

| Part | Status |
|---|---|
| 1. Data connector | done |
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

Extracts the three nuclear-outage routes and stores one Parquet file per route:

```
data/
  raw/national/data.parquet     key: period
  raw/facility/data.parquet     key: period, facility_id
  raw/generator/data.parquet    key: period, facility_id, generator_id
  rejected/<route>/<runId>.jsonl   rows that failed validation, with the reason
  _meta/runs.jsonl                 one line per run: status, counts, watermark, quality summary
```

Columns: `period DATE`, `facility_id`, `facility_name`, `generator_id` (where the grain has them),
`capacity_mw`, `outage_mw`, `percent_outage` (all `DOUBLE`), plus `_ingested_at` and `_run_id`
of the run that first stored the row's current values.

### How it works

- **Pagination**: pages of up to 5000 rows (the EIA maximum), sorted by the full natural key so
  offset paging is stable, until `response.total` is reached.
- **Incremental**: start date = latest stored `period` minus `EIA_LOOKBACK_DAYS` (default 30).
  The watermark is read from the Parquet file itself, so it cannot drift from the data.
- **Re-run safe**: the merge is an upsert on the natural key and the file is replaced with an
  atomic rename. Running twice with the same source leaves the file byte-identical.
- **Validation**: a row needs its key fields (`period`, plus `facility` / `generator` on those
  grains) and `capacity` and `outage` as non-negative numbers in megawatts. `percentOutage` is
  optional because it is derivable. `outage > capacity` is counted but **kept**: hiding it would
  hide a property of the source.
- **Rate limits**: sequential requests with a minimum interval (`EIA_MIN_REQUEST_INTERVAL_MS`),
  exponential backoff with jitter, and `Retry-After` honoured on 429.

### Behaviour on failure

| Situation | What happens | Stored data |
|---|---|---|
| `EIA_API_KEY` missing | Nothing is requested. Exit code 3. | untouched |
| Key rejected (401/403) | Run aborts on the first request; remaining routes are marked skipped. Not retried. Exit code 1. | untouched |
| Network error, timeout, 429, 5xx, truncated body | Retried up to `EIA_MAX_ATTEMPTS` (default 5) with backoff. If it still fails, that route fails; other routes continue. Exit code 2 (partial) or 1 (all failed). | failed route untouched |
| Other 4xx (we sent a bad request) | Route fails immediately, not retried. | failed route untouched |
| Fewer rows than `total`, or `total` changes while paging | Route fails: a short read is never stored as if it were complete. | failed route untouched |
| Some rows invalid, at most `EIA_MAX_REJECT_RATIO` (default 1%) | Invalid rows go to `data/rejected/`, valid rows are loaded, counts are reported. | updated |
| More than `EIA_MAX_REJECT_RATIO` invalid | Route fails and stores nothing. | failed route untouched |
| Same key twice in one extract | Last occurrence wins; counted as `duplicateKeys`. | updated |
| Crash while writing | The new file is written beside the old one and renamed over it only when complete. | previous file intact |
| Two runs at once | The second exits with code 4 (file lock on `data/_meta/run.lock`). | untouched |

The API key is sent as a query parameter (EIA requires it), so URLs are redacted in every log
line, exception and run record.

### Known limitations (Part 1)

- Test fixtures for successful responses are synthetic, written from the EIA documentation
  before an API key was available. Only the invalid-key response is recorded from the live API.
  The connector has not yet run against real data.
- Rows deleted upstream are not deleted locally.
- Requests are sequential, not parallel.
- No schema-evolution handling: unknown fields are ignored, missing required ones reject the row.
