# Outage Explorer

Explore and query U.S. nuclear outage data from the EIA Open Data API, instead of exporting it
by hand into spreadsheets. Four parts: a data connector, a data model, a secure backend and a
web app.

![Fleet dashboard](docs/screenshots/dashboard.png)

## Quick start

The shortest path is Docker only: see "Or with Docker only" below.

To run the code on the host: JDK 17+ and Node 20+ (developed with JDK 17 and Node 22), and a
Kafka broker for the ingestion pipeline (the compose file provides one). Maven comes from the
wrapper in `backend/`. A free EIA API key: https://www.eia.gov/opendata/register.php

```
cp .env.example .env                 # put your key in EIA_API_KEY
docker compose up -d kafka           # 0. the broker the loader publishes to (localhost:9092)

cd backend
./mvnw -q compile exec:java          # 1. load the data and build the model (a few minutes the first time)
./mvnw spring-boot:run               # 2. start the API on http://localhost:8080

cd ../web                            # in a second terminal
npm install
npm run dev                          # 3. open http://localhost:5173
```

On Windows use `mvnw.cmd` instead of `./mvnw`.

Step 1 can be skipped: the service starts without data, and signing in as `admin` and pressing
"Refresh data" does the same load.

`.env` and `data/` are git-ignored. Secrets are only ever read from the environment (or `.env`).

### Or with Docker only

No JDK, Maven or Node needed on the machine; they are inside the images.

```
cp .env.example .env                 # put your key in EIA_API_KEY
docker compose up --build            # then open http://localhost:3000
```

Sign in as `admin` and press "Refresh data" for the first load.

| URL | What |
|---|---|
| http://localhost:3000 | The web app |
| http://localhost:8080 | The API |
| http://localhost:3001 | Grafana, dashboard "Outage Explorer" (user `admin`, password `admin` unless `GRAFANA_ADMIN_PASSWORD` is set) |
| http://localhost:9090 | Prometheus: metrics, alert rules and their state |
| http://localhost:9093 | Alertmanager: alerts that are firing |
| localhost:9092 | Kafka, for a backend run on the host |

Ports can be changed with `WEB_PORT`, `API_PORT`, `GRAFANA_PORT`, `PROMETHEUS_PORT`,
`ALERTMANAGER_PORT` and `KAFKA_PORT`.

| Command | What it does |
|---|---|
| `docker compose up --build` | Builds and starts everything: Kafka, the API, the web app and the monitoring stack. |
| `docker compose run --rm api load --full` | Runs the loader from the command line. Restart the API afterwards (`docker compose restart api`) so it reloads the data; a refresh from the UI does that by itself. |
| `docker compose run --rm api sql "SELECT * FROM dq_issues LIMIT 5"` | Runs SQL against the stored data. |
| `docker compose run --rm -v ./findings:/findings:ro api sql /findings/02_anomalies.sql` | Re-runs a findings file. |
| `docker compose --profile test build` | Runs both test suites inside containers (a failing test fails the build). |
| `docker compose down` | Stops everything; the data volume is kept. `down -v` deletes it. |

What is in the containers:

| Image | Built from | Contains at run time |
|---|---|---|
| `outage-explorer-api` | `maven:3.9-eclipse-temurin-17`, then `eclipse-temurin:17-jre-jammy` | JRE 17 and the application jar (DuckDB is a library inside it), running as a non-root user. |
| `outage-explorer-web` | `node:22-alpine`, then `nginx:1.28-alpine` | nginx with the built static files; forwards `/api` to the API container. |
| `apache/kafka:3.9.1` | as published | One broker in KRaft mode (no ZooKeeper). Holds the two ingestion topics; nothing is persisted. |
| `prom/prometheus:v3.5.0` | as published | Scrapes the API's metrics and evaluates `monitoring/prometheus/alerts.yml`. |
| `prom/alertmanager:v0.28.1` | as published | Groups firing alerts; forwards them to `ALERT_WEBHOOK_URL` if set. |
| `grafana/grafana:12.1.1` | as published | One provisioned dashboard over Prometheus. |

There is no database server: data is Parquet files on the `outage-data` volume.

### Test users

| User | Password | Role | Can do |
|---|---|---|---|
| `viewer` | `viewer-demo` | VIEWER | Catalog, preview and SQL over the two national datasets. |
| `analyst` | `analyst-demo` | ANALYST | Catalog, preview and SQL over all eight datasets. |
| `admin` | `admin-demo` | ADMIN | Everything an Analyst can do, plus refresh. |

These are seeded demo accounts. The passwords can be overridden with `SEED_*_PASSWORD`, and the
token signing key with `AUTH_TOKEN_SECRET` (see `.env.example`).

### Tests

```
cd backend && ./mvnw test            # 258 tests: connector (with an in-JVM Kafka broker), model, API, authorization
cd web && npm test                   # 25 tests: components and the dashboard's query logic
```

## Architecture

```mermaid
flowchart LR
    EIA[EIA API v2<br/>3 nuclear-outage routes]
    subgraph Ingestion [Ingestion pipeline]
        CONN[Connector<br/>plans windows] -->|one request per route and year| REQ[[topic: extract.requests]]
        REQ --> W1[Extract worker]
        REQ --> W2[Extract worker]
        REQ --> W3[... N workers]
        W1 & W2 & W3 -->|validated rows in batches,<br/>then DONE or FAILED| RES[[topic: extract.results]]
        RES --> LOAD[Loader<br/>single writer]
    end
    EIA -.->|paginated, retried| W1 & W2 & W3
    LOAD -->|upsert by natural key| RAW[(data/raw<br/>Parquet by year)]
    RAW -->|8 SELECTs, full rebuild| MODEL[(data/model<br/>Parquet)]
    MODEL -->|loaded into memory| SBX[Per-role DuckDB sandboxes<br/>external access off]
    subgraph Backend [Spring Boot service]
        AUTH[Login + JWT] --> POL[AccessPolicy]
        POL --> CAT[Catalog]
        POL --> PRE[Data preview]
        POL --> SQL[Read-only SQL<br/>parse, check tables, run]
        POL --> REF[Refresh job]
        CAT & PRE & SQL --> SBX
        MET[Metrics + status]
    end
    REF --> CONN
    WEB[React web app] -->|/api, bearer token| AUTH
    PROM[Prometheus] -->|scrape with token| MET
    PROM -->|alert rules| AM[Alertmanager]
    GRAF[Grafana] --> PROM
```

- **One application process.** The connector, the workers, the loader and the model builder are
  plain Java classes with their own command-line entry points; the service runs the same
  classes when an Admin refreshes.
- **Topics carry the ingestion work.** Fetching from EIA is done by parallel workers reading a
  Kafka topic; storing is done by one loader reading another. Delivery is at-least-once and
  the store is an upsert, so a message delivered twice changes nothing.
- **Storage is files.** Raw and model data are Parquet on disk. There is no database server.
  DuckDB is embedded: it writes the Parquet, runs the model SQL and answers queries.
- **The model is derived.** It is rebuilt from raw after every load and can always be deleted.
- **Queries never touch the files.** The service copies the model into memory at startup and
  after each refresh, one sealed database per set of readable datasets.
- **The service reports on itself.** Metrics for data freshness, refresh outcome and API use;
  alert rules on them; a dashboard; and a status banner inside the app.

## Assumptions

- A single analyst team on one machine: one service instance, local disk, a handful of users.
- EIA publishes once a day and occasionally revises recent days; anything older than 30 days is
  treated as final unless a full reload is run.
- The generator route is the most detailed truth EIA offers. Where grains could disagree, the
  product reports both rather than choosing one (they do not disagree today; see FINDINGS.md).
- "Facility- or generator-level detail" (what a Viewer must never see) is read broadly: any
  dataset with facility or generator rows, identifiers or names, and also the data-quality
  datasets built from them.
- Authentication only needs to be good enough to demonstrate authorization (the brief says a
  simplified implementation is fine).

## Documents

- `FINDINGS.md`: reconciliation of the three grains and the anomalies found, with the queries.
- `DECISIONS.md`: the open questions of the brief, each with the choice, an alternative and why.
- `docs/ER.md`: data model, ER diagram, keys, types, metric definition.
- `PRODUCT.md`: UX decisions, what was left out, what would come next.
- `NOTES.md`: engineering notes (AI use, what it got wrong, how the work was verified).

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

A full first load is about 240 requests. With `EIA_PARALLELISM=8` it took about two minutes
here; the default is 4 and was not timed for a full load. `--from YYYY-MM-DD` / `--to YYYY-MM-DD` restrict the range.

Loaded on 2026-12-07 (2007-01-01 to 2026-12-07): national 7,280 rows, facility 440,154,
generator 718,172.

### How it works

- **Metadata first**: the route's metadata endpoint gives the available period range and is
  checked for the columns and facets the connector depends on. If one is gone, the route fails
  before any data is read.
- **Windows over Kafka topics**: history is split into calendar-year windows. The connector
  publishes one request per (route, window) to `outage.extract.requests`. `EIA_PARALLELISM`
  workers (default 4) in one consumer group fetch windows in parallel, across all three routes
  at once, and publish the validated rows in batches, then a `DONE` or `FAILED`, to
  `outage.extract.results`. A single loader stores each window when its `DONE` arrives.
- **At-least-once, idempotent**: offsets are committed only after the work for a message is
  finished, so a message can be delivered twice but never lost. Rows are buffered by natural
  key and stored with an upsert, so a second delivery changes nothing. Every message carries
  the run id; whatever a run that died left on a topic is ignored by the next one.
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
| Kafka not reachable | The run fails after about 15 seconds of trying, before any call to EIA, and says where it looked. Exit code 6. | untouched |
| Key rejected (401/403) | Run aborts on the first request; remaining routes are marked skipped. Not retried. Exit code 1. | untouched |
| Network error, timeout, 429, 5xx, truncated body | Retried up to `EIA_MAX_ATTEMPTS` (default 5) with backoff. If it still fails, that window fails and the route is reported as failed; other windows and routes continue. Exit code 2 (partial) or 1 (all failed). | windows that completed are stored |
| Other 4xx (we sent a bad request) | Window fails immediately, not retried. | other windows stored |
| A short page that is not the last one, or `total` changing while paging | Window fails: a short read is never stored as if it were complete. | other windows stored |
| Batches of a window do not add up to the count in its `DONE` | Window fails: an incomplete window is never stored. | other windows stored |
| The run does not finish within `EIA_RUN_TIMEOUT_S` (default 30 minutes) | Pending windows are reported as timed out. | completed windows stored |
| Metadata no longer lists a column or facet we need | Route fails before reading data. | untouched |
| Some rows invalid, at most `EIA_MAX_REJECT_RATIO` (default 1%) | Invalid rows go to `data/rejected/`, valid rows are loaded, counts are reported. | updated |
| More than `EIA_MAX_REJECT_RATIO` of a window invalid | That window is not stored and the route fails. | other windows stored |
| Same key twice in one extract | Last occurrence wins; counted as `duplicateKeys`. | updated |
| Crash while writing | The new file is written beside the old one and renamed over it only when complete. | previous file intact |
| Two runs at once | The second exits with code 4 (file lock on `data/_meta/run.lock`). | untouched |

The API key is sent as a query parameter (EIA requires it), so URLs are redacted in every log
line, exception and run record.

## Part 2: Data model

The loader rebuilds the model after every successful load. To rebuild it alone:

```
cd backend
./mvnw -q compile exec:java -Dexec.mainClass=io.outageexplorer.model.ModelCli
```

Eight Parquet files in `data/model/`, each defined by one SELECT in
`backend/src/main/resources/model/`:

| Dataset | Grain | What it is |
|---|---|---|
| `fact_generator_outage` | day, facility, generator | Source of truth. Recomputed percentage, full-outage streak. |
| `fact_facility_outage` | day, facility | Published values beside the sum of the facility's generators and the gap. |
| `fact_national_outage` | day | As published. |
| `dim_facility` | facility | Name, first and last day, whether it is still listed. |
| `dim_generator` | facility, generator | First and last day, days absent, capacity. |
| `metric_fleet_offline_daily` | calendar day | US-08: share of fleet capacity offline, with the context needed to read it. |
| `dq_reconciliation_daily` | calendar day | Fleet totals per grain, largest gap, status. |
| `dq_issues` | finding | Result of the automated data-quality checks. |

To query the data from the command line (raw routes are `raw_national`, `raw_facility`,
`raw_generator`; model datasets go by their names):

```
./mvnw -q exec:java -Dexec.mainClass=io.outageexplorer.tools.SqlCli -Dexec.args="'SELECT * FROM dq_issues LIMIT 5'"
./mvnw -q exec:java -Dexec.mainClass=io.outageexplorer.tools.SqlCli -Dexec.args=../findings/02_anomalies.sql
```

## Part 3: Backend service

### API

All endpoints except login and health need `Authorization: Bearer <token>`.

| Method and path | Who | What |
|---|---|---|
| `POST /api/auth/login` | anyone | `{username, password}` to `{token, expiresAt, user}`. |
| `GET /api/me` | any user | Name, role, whether the user may refresh. |
| `GET /api/datasets` | any user | The datasets this user may read, with columns, types, descriptions, row counts and metric definitions. |
| `GET /api/datasets/{name}` | per dataset | One dataset. |
| `GET /api/datasets/{name}/rows?from=&to=&facility=&page=&size=` | per dataset | A page of rows, filtered by date range and facility. |
| `POST /api/query` | per dataset referenced | `{sql}` to `{columns, rows, rowCount, truncated, elapsedMs, datasets}`. |
| `POST /api/refresh` | Admin | `{mode: "incremental" or "full"}`. Answers 202 with a job. |
| `GET /api/refresh/{id}`, `GET /api/refresh` | Admin | Job status; recent jobs. |
| `GET /api/status` | any user | How recent the data is, and the alerts this role should see. |
| `GET /actuator/health` | anyone | `{"status":"UP"}`. |
| `GET /actuator/prometheus` | scrape token | Metrics, for Prometheus. |

Errors always have the same shape: `{"error": {"code": "...", "message": "..."}}`.

| Status | Codes |
|---|---|
| 400 | `INVALID_REQUEST`, `INVALID_SQL`, `QUERY_FAILED` |
| 401 | `UNAUTHENTICATED`, `INVALID_CREDENTIALS` |
| 403 | `FORBIDDEN` |
| 404 | `DATASET_NOT_FOUND`, `JOB_NOT_FOUND`, `NOT_FOUND` |
| 408 | `QUERY_TIMEOUT` |
| 409 | `REFRESH_IN_PROGRESS` |
| 503 | `DATA_NOT_LOADED` |

Example:

```
TOKEN=$(curl -s localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"username":"analyst","password":"analyst-demo"}' | sed 's/.*"token":"\([^"]*\)".*/\1/')
curl -s localhost:8080/api/query -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"sql":"SELECT period, offline_share_pct FROM metric_fleet_offline_daily ORDER BY period DESC LIMIT 5"}'
```

### How authorization works

1. **Authentication** (`SecurityConfig`): every request except login and health must carry a
   token this service signed. Tokens are JWTs (HS256) with the user's name and role.
2. **One policy class** (`AccessPolicy`): datasets are classified `NATIONAL` or `DETAIL` in
   `catalog.json`; a role is cleared for classifications. Catalog, preview, SQL and refresh all
   call it before reading anything.
3. **SQL** (`QueryService`, `SqlInspector`): the statement is parsed by DuckDB, must be a single
   SELECT, and every table in its syntax tree must be a dataset the user may read. One
   forbidden table anywhere refuses the whole query.
4. **Sandbox** (`QueryEngine`): each role's queries run in an in-memory database that contains
   only that role's datasets, with file and network access off, configuration locked, a
   timeout, a row cap, and a transaction that is always rolled back. This still holds if
   step 3 has a bug.

`DECISIONS.md` items 5, 6, 11 and 12 give the reasoning.

### Known limitations (Part 3)

- Authentication is simplified: three seeded users, no password change, no lockout or rate
  limit on login, no token revocation. A token keeps its role until it expires (8 hours).
- Refresh jobs are kept in memory and lost on restart; one instance only.
- The query row cap is fixed per request; there is no pagination of SQL results and no result
  cache.
- `range()`, `PIVOT` and other table functions are refused by the SQL allowlist.
- No OpenAPI document; the table above is the contract.
- The whole model is held in memory (one full copy, plus the Viewer's two small datasets).
  Fine for 1.2 million rows; the footprint was not measured.

## Monitoring and alerts

![Grafana dashboard](docs/screenshots/grafana.png)

**Metrics.** The API publishes them at `/actuator/prometheus`, defined in one class
(`AppMetrics`). The endpoint only answers a request carrying the scrape token (`METRICS_TOKEN`);
a user's login token does not open it, and with no token configured it is closed.

| Question | Metrics |
|---|---|
| Is the data fresh and sound? | `outage_data_latest_period_timestamp_seconds`, `outage_dataset_rows`, `outage_dq_findings{check,severity}` |
| Is the refresh working? | `outage_refresh_last_succeeded`, `outage_refresh_runs_total{status}`, `outage_refresh_duration_seconds`, `outage_refresh_last_rows_rejected`, `outage_refresh_last_routes_failed` |
| How is the API used and refused? | `outage_query_duration_seconds{role,outcome}`, `outage_access_denied_total{role,capability}`, `outage_logins_total{outcome}`, plus Spring Boot's `http_server_requests_*` and JVM metrics |

**Alerts.** `monitoring/prometheus/alerts.yml`:

| Alert | Fires when | Severity |
|---|---|---|
| `ApiDown` | Prometheus cannot scrape the API for 1 minute | critical |
| `ApiServerErrors` | sustained 5xx responses | warning |
| `SlowQueries` | 95% of SQL requests take over 5 s for 10 minutes | warning |
| `NoDataLoaded` | the service has had no data for 10 minutes | critical |
| `DataStale` | the latest day in the data is more than 3 days old | warning |
| `RefreshFailed` | the last refresh failed or was partial | critical |
| `RowsRejected` | the last refresh rejected rows | warning |
| `DataQualityErrors` | any `error` finding in `dq_issues` (grains disagree, impossible value) | critical |
| `LoginFailuresBurst` | more than 10 failed logins in 5 minutes | warning |
| `AccessDeniedBurst` | one role is refused more than 20 times in 5 minutes | warning |

**Where alerts go.** By default they are visible in Alertmanager (port 9093), Prometheus (port
9090) and the Grafana dashboard, and are not sent anywhere. Set `ALERT_WEBHOOK_URL` in `.env`
and Alertmanager also POSTs each alert, and its resolution, to that URL.

**Inside the app.** `GET /api/status` feeds a banner at the top of every page: everyone is told
when the data is stale or missing; a failed refresh is reported to roles that may refresh; and
data-quality errors to roles cleared for detail data.

### Known limitations (monitoring)

- `RefreshFailed` and the refresh metrics reset when the API restarts: they describe refreshes
  run by the current process. The durable record is `data/_meta/runs.jsonl`.
- No metrics from Kafka itself (broker health, consumer lag).
- Alert thresholds are first guesses; none has been tuned against real traffic.
- The webhook payload is Alertmanager's own format. Slack or Teams need a relay or a receiver
  of their own type added to `monitoring/alertmanager/webhook.yml`.

## Part 4: Web application

`web/` is a React + Vite + TypeScript app with no UI or chart library. In development the Vite
server forwards `/api` to the backend, so the browser sees one origin.

| Screen | What it does |
|---|---|
| Login | Signs in; returns to the page that was asked for. |
| Datasets (sidebar) | Lists exactly what the backend returns for the signed-in user. |
| Dataset | Description, columns with types, filters by date and facility, table paginated by the backend. |
| SQL | Runs one statement, shows rows or the backend's error, warns when the result was cut. History and CSV export. |
| Dashboard | The US-08 metric and its context: tiles, four line charts and a ranking, all driven by one filter bar (date range, granularity, facility). |
| Refresh data (Admin) | Starts a refresh, polls the job, shows the outcome per route. |

Every screen distinguishes loading, empty, error and "not allowed".

The dashboard with one facility selected and the whole history: every chart and the ranking
follow the same filters, and the three years the plant was not listed stay empty.

![Dashboard filtered to one facility](docs/screenshots/dashboard-facility.png)
![Dataset table](docs/screenshots/dataset.png)
![SQL box](docs/screenshots/sql.png)
![Viewer opening a detail dataset by URL](docs/screenshots/viewer-not-allowed.png)

### Known limitations (Part 4)

- The session lives in `sessionStorage`: it survives a reload and ends with the tab. A script
  injected into the page could read the token; the app renders no HTML from data, which is the
  mitigation, not a guarantee.
- No production build is wired into the backend. `npm run build` produces `web/dist`, which
  would need a static host that forwards `/api`.
- No SQL autocomplete; dataset names can be inserted from chips above the editor.
- Light theme only. Keyboard and screen-reader basics are covered (labels, roles, focus
  outlines, a table alternative to the chart) but no accessibility audit was run.
- The dataset table's facility filter takes an id, not a name (the dashboard's takes a name).
- A chart cannot have more points than the backend's row limit (1,000), so the finest
  granularities are disabled for long ranges.

### Known limitations (Part 2)

- The model is rebuilt in full on every load. Fine at this size (1.1 million rows), not at a
  hundred times it.
- No history of the model or of revised values: a refresh that changes a past value overwrites
  it. The raw rows record the run that last changed them (`_run_id`, `_ingested_at`), not the
  previous value.
- The 365-day threshold for "long outage" is a judgement call.

### Known limitations (Part 1)

- A route with a failed window is left with a hole (that year) until the next run. The run
  record says so (`PARTIAL`, with the failing window), but nothing rolls back the rest.
- Ingestion needs a Kafka broker, and the pipeline has a fixed cost per run: creating topics
  and consumers and waiting for partitions to be assigned. Measured on the development
  machine against the real EIA API, the daily incremental refresh went from about 8 seconds
  (thread pool) to about 30 seconds (topics).
- A run lives in one process. If that process dies the run is gone; running again is safe, but
  nothing resumes it.
- Rows deleted upstream are not deleted locally.
- Pagination tests use small synthetic pages; one real day per route and the three metadata
  responses are recorded from the live API (`backend/src/test/resources/eia/recorded/`).
- Only the three known data columns are read. A new EIA column is ignored, not picked up.
