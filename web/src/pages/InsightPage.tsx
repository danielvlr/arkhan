import { useEffect, useMemo, useState } from "react";
import { useOutletContext } from "react-router-dom";
import { api, type Dataset } from "../api";
import { BarChart } from "../components/BarChart";
import { DataTable } from "../components/DataTable";
import { LineChart } from "../components/LineChart";
import { Empty, Failure, Loading } from "../components/States";
import {
  FACILITIES_SQL,
  isoDaysBefore,
  MAX_POINTS,
  pointsFor,
  pointsOf,
  RANGE_SQL,
  rankingSql,
  resolveGranularity,
  toSeries,
  trendSql,
  type Filters,
  type Granularity,
} from "../insightQuery";
import { useAsync } from "../useAsync";

const BLUE = "#257de0";
const ORANGE = "#f47230";

const PRESETS: { label: string; days: number | null }[] = [
  { label: "12 months", days: 365 },
  { label: "5 years", days: 5 * 365 },
  { label: "All", days: null },
];

const GRAINS: { value: Granularity | "auto"; label: string }[] = [
  { value: "auto", label: "Auto" },
  { value: "day", label: "Daily" },
  { value: "week", label: "Weekly" },
  { value: "month", label: "Monthly" },
];

/**
 * The fleet dashboard: one filter bar, several charts, and every chart obeys the same filters.
 *
 * All line charts and the tiles are drawn from a single query result, so they cannot show
 * different ranges or grains from each other, and they share one crosshair. The ranking is a
 * second query built from the same filter object.
 */
export function InsightPage() {
  const { datasets } = useOutletContext<{ datasets: Dataset[] }>();
  // What the backend listed for this user decides what the dashboard offers; no role names here.
  const detail = datasets.some((d) => d.name === "fact_generator_outage") && datasets.some((d) => d.name === "dim_facility");

  const bounds = useAsync(() => api.query(RANGE_SQL), []);
  const min = bounds.data?.rows[0]?.[0] as string | null | undefined;
  const max = bounds.data?.rows[0]?.[1] as string | null | undefined;

  const [filters, setFilters] = useState<Filters | null>(null);
  const [hover, setHover] = useState<number | null>(null);

  // Default range once we know what data exists: the last 12 months of it.
  useEffect(() => {
    if (max && min && !filters) {
      const from = isoDaysBefore(max, 364);
      setFilters({ from: from < min ? min : from, to: max, granularity: "auto", facility: "" });
    }
  }, [min, max, filters]);

  const facilities = useAsync(() => (detail ? api.query(FACILITIES_SQL) : Promise.resolve(null)), [detail]);
  const definition = useAsync(() => api.dataset("metric_fleet_offline_daily"), []);

  const valid = filters !== null && filters.from <= filters.to;
  const grain = valid ? resolveGranularity(filters) : "day";
  const tooFine = valid && pointsFor(grain, filters.from, filters.to) > MAX_POINTS;
  const runnable = valid && !tooFine;

  const trend = useAsync(() => (runnable ? api.query(trendSql(filters, detail)) : Promise.resolve(null)), [
    runnable ? JSON.stringify(filters) : "",
    detail,
  ]);
  const ranking = useAsync(() => (runnable && detail ? api.query(rankingSql(filters)) : Promise.resolve(null)), [
    runnable ? JSON.stringify(filters) : "",
    detail,
  ]);

  const series = useMemo(() => toSeries(trend.data?.rows ?? [], grain), [trend.data, grain]);
  useEffect(() => setHover(null), [trend.data]);

  if (bounds.loading) return <Loading what="Loading dashboard" />;
  if (bounds.error) return <Failure error={bounds.error} onRetry={bounds.reload} />;
  if (!min || !max || !filters) return <Empty>No data has been loaded yet.</Empty>;

  const set = (patch: Partial<Filters>) => setFilters({ ...filters, ...patch });
  const last = [...series.columns].reverse().find((row) => row[0] !== null);
  const lastDate = last ? series.dates[series.columns.lastIndexOf(last)] : null;
  const facilityName = facilities.data?.rows.find((row) => row[0] === filters.facility)?.[1];
  const scope = filters.facility ? String(facilityName ?? filters.facility) : "U.S. nuclear fleet";
  const shared = { hoverIndex: hover, onHover: setHover };

  return (
    <section>
      <header className="page-header">
        <h2>Fleet dashboard</h2>
        <p className="muted">
          {scope} · {filters.from} to {filters.to} · {grain === "day" ? "daily" : grain === "week" ? "weekly" : "monthly"} values
        </p>
      </header>

      <form className="filters filter-bar" aria-label="Dashboard filters" onSubmit={(e) => e.preventDefault()}>
        <div className="presets" role="group" aria-label="Quick ranges">
          {PRESETS.map((preset) => {
            const from = preset.days === null ? min : isoDaysBefore(max, preset.days - 1) < min ? min : isoDaysBefore(max, preset.days - 1);
            const active = filters.from === from && filters.to === max;
            return (
              <button key={preset.label} type="button" className={active ? "" : "secondary"} aria-pressed={active} onClick={() => set({ from, to: max })}>
                {preset.label}
              </button>
            );
          })}
        </div>
        <label>
          From
          <input type="date" value={filters.from} min={min} max={max} onChange={(e) => e.target.value && set({ from: e.target.value })} />
        </label>
        <label>
          To
          <input type="date" value={filters.to} min={min} max={max} onChange={(e) => e.target.value && set({ to: e.target.value })} />
        </label>
        <label>
          Granularity
          <select value={filters.granularity} onChange={(e) => set({ granularity: e.target.value as Filters["granularity"] })}>
            {GRAINS.map((g) => (
              <option key={g.value} value={g.value} disabled={g.value !== "auto" && valid && pointsFor(g.value, filters.from, filters.to) > MAX_POINTS}>
                {g.label}
              </option>
            ))}
          </select>
        </label>
        {detail && (
          <label>
            Facility
            <select value={filters.facility} onChange={(e) => set({ facility: e.target.value })}>
              <option value="">All facilities</option>
              {facilities.data?.rows.map((row) => (
                <option key={String(row[0])} value={String(row[0])}>
                  {String(row[1])}
                  {row[2] === false ? " (no longer listed)" : ""}
                </option>
              ))}
            </select>
          </label>
        )}
      </form>

      {!valid && <div className="state state-warning" role="alert">"From" must not be after "To".</div>}
      {tooFine && (
        <div className="state state-warning" role="alert">
          This range has too many points for the selected granularity (limit {MAX_POINTS.toLocaleString("en-US")}). Choose a coarser
          one, or Auto.
        </div>
      )}
      {trend.error && <Failure error={trend.error} onRetry={trend.reload} />}
      {runnable && trend.loading && !trend.data && <Loading what="Loading charts" />}

      {runnable && trend.data && !trend.error && (series.dates.length === 0 ? (
        <Empty>No data for these filters.</Empty>
      ) : (
        <div aria-busy={trend.loading}>
          {last && (
            <div className="tiles">
              <div className="tile">
                <div className="tile-label">Capacity offline, {lastDate}</div>
                <div className="tile-value">{last[0]?.toFixed(2)}%</div>
                <div className="muted">
                  {last[2]?.toLocaleString("en-US", { maximumFractionDigits: 0 })} of {last[3]?.toLocaleString("en-US", { maximumFractionDigits: 0 })} MW
                </div>
              </div>
              <div className="tile">
                <div className="tile-label">Excluding units offline 365+ days</div>
                <div className="tile-value">{last[1] === null ? "—" : `${last[1].toFixed(2)}%`}</div>
                <div className="muted">same period</div>
              </div>
              <div className="tile">
                <div className="tile-label">Units fully offline</div>
                <div className="tile-value">{last[4]?.toLocaleString("en-US", { maximumFractionDigits: 1 })}</div>
                <div className="muted">of {last[5]?.toLocaleString("en-US", { maximumFractionDigits: 1 })} listed</div>
              </div>
            </div>
          )}

          <div className="chart-grid">
            <figure className="card">
              <figcaption>Share of capacity offline</figcaption>
              <LineChart
                points={pointsOf(series, [0, 1])}
                series={[{ name: "All listed units", color: BLUE }, { name: "Excluding units offline 365+ days", color: ORANGE }]}
                unit="%"
                {...shared}
              />
            </figure>
            <figure className="card">
              <figcaption>Capacity offline (MW)</figcaption>
              <LineChart points={pointsOf(series, [2])} series={[{ name: "Capacity offline", color: BLUE }]} unit=" MW" decimals={0} {...shared} />
            </figure>
            <figure className="card">
              <figcaption>Listed capacity (MW, axis does not start at zero)</figcaption>
              <LineChart points={pointsOf(series, [3])} series={[{ name: "Listed capacity", color: BLUE }]} unit=" MW" decimals={0} fitToData {...shared} />
            </figure>
            <figure className="card">
              <figcaption>Units fully offline</figcaption>
              <LineChart points={pointsOf(series, [4])} series={[{ name: "Units fully offline", color: BLUE }]} unit="" decimals={1} {...shared} />
            </figure>
            {detail && (
              <figure className="card card-wide">
                <figcaption>
                  {filters.facility ? `Capacity offline by unit of ${scope}` : "Facilities with the most capacity offline"} (GW-days in range)
                </figcaption>
                {ranking.error && <Failure error={ranking.error} onRetry={ranking.reload} />}
                {ranking.loading && !ranking.data && <Loading />}
                {ranking.data && !ranking.error && (ranking.data.rows.length === 0 ? (
                  <Empty>Nothing was offline in this range.</Empty>
                ) : (
                  <BarChart bars={ranking.data.rows.map((row) => ({ label: String(row[0]), value: Number(row[1]) }))} unit="GW-days" />
                ))}
              </figure>
            )}
          </div>

          <details>
            <summary>Show the charted values as a table</summary>
            <DataTable columns={trend.data.columns} rows={trend.data.rows} caption="Values behind the charts" />
          </details>
        </div>
      ))}

      {definition.data?.metric && (
        <aside className="caveats">
          <h3>How to read the share</h3>
          <p>{definition.data.metric.definition}</p>
          <ul>
            {definition.data.metric.caveats.map((caveat) => (
              <li key={caveat}>{caveat}</li>
            ))}
          </ul>
        </aside>
      )}
    </section>
  );
}
