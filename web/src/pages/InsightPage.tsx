import { useState } from "react";
import { api, type Cell } from "../api";
import { DataTable } from "../components/DataTable";
import { LineChart, type Point } from "../components/LineChart";
import { Empty, Failure, Loading } from "../components/States";
import { useAsync } from "../useAsync";

type Range = "1y" | "5y" | "all";

const DATASET = "metric_fleet_offline_daily";

// For week and month buckets the share is recomputed as a ratio of sums over the bucket,
// the same way the daily metric is defined. Averaging daily percentages would weight a
// summer day (lower capacity) the same as a winter one.
const BUCKETED = (bucket: string, since: string) => `
SELECT strftime(date_trunc('${bucket}', period), '%Y-%m-%d') AS period,
       round(100 * sum(outage_mw) / sum(capacity_mw), 2) AS offline_share_pct,
       round(100 * sum(outage_mw - long_outage_capacity_mw) / sum(capacity_mw - long_outage_capacity_mw), 2) AS excl_long_outage_pct
FROM ${DATASET}
WHERE has_data ${since}
GROUP BY 1
ORDER BY 1`;

const QUERIES: Record<Range, { label: string; grain: string; sql: string }> = {
  "1y": {
    label: "Last 12 months",
    grain: "daily",
    sql: `
SELECT strftime(period, '%Y-%m-%d') AS period,
       round(offline_share_pct, 2) AS offline_share_pct,
       round(offline_share_excl_long_outage_pct, 2) AS excl_long_outage_pct
FROM ${DATASET}
WHERE period > (SELECT max(period) FROM ${DATASET}) - INTERVAL 1 YEAR
ORDER BY 1`,
  },
  "5y": {
    label: "Last 5 years",
    grain: "weekly",
    sql: BUCKETED("week", `AND period > (SELECT max(period) FROM ${DATASET}) - INTERVAL 5 YEAR`),
  },
  all: { label: "All history", grain: "monthly", sql: BUCKETED("month", "") },
};

const LATEST = `
SELECT strftime(period, '%Y-%m-%d'), offline_share_pct, offline_share_excl_long_outage_pct, outage_mw, capacity_mw,
       units_fully_offline, units_reporting
FROM ${DATASET} WHERE has_data ORDER BY period DESC LIMIT 1`;

const SERIES = [
  { name: "All listed units", color: "#257de0" },
  { name: "Excluding units offline 365+ days", color: "#f47230" },
];

const num = (value: Cell) => (typeof value === "number" ? value : null);

export function InsightPage() {
  const [range, setRange] = useState<Range>("1y");
  const definition = useAsync(() => api.dataset(DATASET), []);
  const latest = useAsync(() => api.query(LATEST), []);
  const trend = useAsync(() => api.query(QUERIES[range].sql), [range]);

  const points: Point[] = (trend.data?.rows ?? []).map((row) => ({ date: String(row[0]), values: [num(row[1]), num(row[2])] }));
  const now = latest.data?.rows[0];
  const metric = definition.data?.metric;

  return (
    <section>
      <header className="page-header">
        <h2>Share of fleet capacity offline</h2>
        {metric && <p>{metric.definition}</p>}
      </header>

      {latest.error && <Failure error={latest.error} onRetry={latest.reload} />}
      {now && (
        <div className="tiles">
          <div className="tile">
            <div className="tile-label">Offline on {now[0]}</div>
            <div className="tile-value">{Number(now[1]).toFixed(2)}%</div>
            <div className="muted">
              {Number(now[3]).toLocaleString("en-US", { maximumFractionDigits: 0 })} of{" "}
              {Number(now[4]).toLocaleString("en-US", { maximumFractionDigits: 0 })} MW
            </div>
          </div>
          <div className="tile">
            <div className="tile-label">Excluding units offline 365+ days</div>
            <div className="tile-value">{now[2] === null ? "—" : `${Number(now[2]).toFixed(2)}%`}</div>
            <div className="muted">same day</div>
          </div>
          <div className="tile">
            <div className="tile-label">Units fully offline</div>
            <div className="tile-value">{String(now[5])}</div>
            <div className="muted">of {String(now[6])} listed</div>
          </div>
        </div>
      )}

      <div className="actions" role="group" aria-label="Time range">
        {(Object.keys(QUERIES) as Range[]).map((key) => (
          <button key={key} type="button" className={key === range ? "" : "secondary"} aria-pressed={key === range} onClick={() => setRange(key)}>
            {QUERIES[key].label}
          </button>
        ))}
        <span className="muted">{QUERIES[range].grain} values</span>
      </div>

      {trend.loading && !trend.data && <Loading what="Loading trend" />}
      {trend.error && <Failure error={trend.error} onRetry={trend.reload} />}
      {trend.data && !trend.error && (points.length === 0 ? (
        <Empty>No data for this range yet.</Empty>
      ) : (
        <div aria-busy={trend.loading}>
          <LineChart points={points} series={SERIES} unit="%" />
          <details>
            <summary>Show these values as a table</summary>
            <DataTable columns={trend.data.columns} rows={trend.data.rows} caption="Fleet offline share" />
          </details>
        </div>
      ))}

      {metric && (
        <aside className="caveats">
          <h3>Before reading too much into it</h3>
          <ul>
            {metric.caveats.map((caveat) => (
              <li key={caveat}>{caveat}</li>
            ))}
          </ul>
        </aside>
      )}
    </section>
  );
}
