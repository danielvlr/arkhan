# Data model

Raw layer: one Parquet dataset per EIA route, partitioned by year (`data/raw/<route>/year=YYYY/`).
Model layer: eight Parquet files in `data/model/`, rebuilt from raw after every load. Each is
defined by one SELECT in `backend/src/main/resources/model/<name>.sql`.

```mermaid
erDiagram
    dim_facility ||--o{ dim_generator : "has"
    dim_facility ||--o{ fact_facility_outage : "reported daily"
    dim_generator ||--o{ fact_generator_outage : "reported daily"
    fact_facility_outage ||--o{ fact_generator_outage : "same period and facility"
    fact_national_outage ||--o{ fact_facility_outage : "same period"
    metric_fleet_offline_daily |o--o| fact_national_outage : "same period"
    metric_fleet_offline_daily ||--|| dq_reconciliation_daily : "same period"
    dim_generator ||--o{ dq_issues : "may have"

    dim_facility {
        VARCHAR facility_id PK "EIA plant code"
        VARCHAR facility_name "latest published name"
        DATE first_period
        DATE last_period
        INTEGER days_reported
        INTEGER generator_count
        BOOLEAN in_facility_route
        BOOLEAN in_generator_route
        BOOLEAN is_active "listed on the latest day"
    }
    dim_generator {
        VARCHAR facility_id PK, FK
        VARCHAR generator_id PK "1..4, unique only within a facility"
        DATE first_period
        DATE last_period
        INTEGER days_reported
        INTEGER days_absent "published days without this unit"
        DOUBLE latest_capacity_mw
        DOUBLE max_capacity_mw
        BOOLEAN is_active
    }
    fact_generator_outage {
        DATE period PK
        VARCHAR facility_id PK, FK
        VARCHAR generator_id PK, FK
        DOUBLE capacity_mw
        DOUBLE outage_mw
        DOUBLE outage_pct "recomputed, NULL if capacity is 0"
        DOUBLE percent_outage_reported "as published by EIA"
        BOOLEAN is_full_outage
        INTEGER full_outage_streak_days
    }
    fact_facility_outage {
        DATE period PK
        VARCHAR facility_id PK, FK
        DOUBLE capacity_mw
        DOUBLE outage_mw
        DOUBLE outage_pct
        DOUBLE percent_outage_reported
        INTEGER generators_reporting
        DOUBLE generator_capacity_mw "sum of its generators"
        DOUBLE generator_outage_mw
        DOUBLE capacity_gap_mw "facility minus generators"
        DOUBLE outage_gap_mw
    }
    fact_national_outage {
        DATE period PK
        DOUBLE capacity_mw
        DOUBLE outage_mw
        DOUBLE outage_pct
        DOUBLE percent_outage_reported
    }
    metric_fleet_offline_daily {
        DATE period PK "every calendar day"
        BOOLEAN has_data
        VARCHAR source "generator or national"
        DOUBLE capacity_mw
        DOUBLE outage_mw
        DOUBLE offline_share_pct "US-08"
        INTEGER units_reporting
        INTEGER units_fully_offline
        DOUBLE long_outage_capacity_mw
        DOUBLE offline_share_excl_long_outage_pct
        DOUBLE national_route_pct
        DOUBLE capacity_gap_vs_national_mw
        DOUBLE outage_gap_vs_national_mw
    }
    dq_reconciliation_daily {
        DATE period PK "every calendar day"
        VARCHAR status "match, mismatch, incomplete"
        DOUBLE national_capacity_mw
        DOUBLE facility_capacity_mw
        DOUBLE generator_capacity_mw
        DOUBLE max_capacity_gap_mw
        DOUBLE max_outage_gap_mw
        INTEGER facility_rows
        INTEGER generator_rows
    }
    dq_issues {
        VARCHAR check_id
        VARCHAR severity "error, warning, info"
        DATE period
        DATE period_end
        VARCHAR facility_id FK "nullable"
        VARCHAR generator_id "nullable"
        VARCHAR detail
    }
```

## Keys and relationships

| Dataset | Primary key | Notes |
|---|---|---|
| `dim_facility` | `facility_id` | Built from both the facility and generator routes, so every generator has a facility row. |
| `dim_generator` | `facility_id, generator_id` | `generator_id` repeats across facilities (it only takes the values 1 to 4). |
| `fact_generator_outage` | `period, facility_id, generator_id` | Source of truth for all aggregates. |
| `fact_facility_outage` | `period, facility_id` | Published values with the generator sums beside them. |
| `fact_national_outage` | `period` | As published. |
| `metric_fleet_offline_daily` | `period` | Calendar spine: includes days with no data. |
| `dq_reconciliation_daily` | `period` | Calendar spine. |
| `dq_issues` | none (a log of findings) | `period, check_id, facility_id, generator_id` identifies a finding. |

Parquet has no constraints, so keys are enforced where data enters: the connector's merge is an
upsert on the natural key and refuses a batch that repeats one, and `ModelBuilderTest` plants
orphans and mismatches to check the model reports them.

## Types

Dates are `DATE`. Megawatts and percentages are `DOUBLE`: the source publishes at most three
decimals, sums are rounded to three in the model, and comparisons use a 0.05 MW tolerance.
`facility_id` is `VARCHAR` although it looks numeric, because it is an identifier and is never
used in arithmetic.

## US-08: share of fleet capacity offline

`metric_fleet_offline_daily.offline_share_pct = 100 * sum(outage_mw) / sum(capacity_mw)` over every
generator published that day. A ratio of sums, not an average of unit percentages. The full
definition, with the three caveats found in the data, is the header comment of
`backend/src/main/resources/model/metric_fleet_offline_daily.sql`.
