// The dashboard's filters and the SQL they turn into. Pure functions, no React, so the rules
// (which grain fits, what the queries look like, how gaps are kept) can be tested directly.

import type { Cell } from "./api";
import type { Point } from "./components/LineChart";

export type Granularity = "day" | "week" | "month";

/** The one set of filters every chart on the dashboard obeys. */
export interface Filters {
  from: string; // ISO date, inclusive
  to: string; // ISO date, inclusive
  granularity: Granularity | "auto";
  /** Empty = the whole fleet. Only offered to roles that can read facility-level data. */
  facility: string;
}

/** The backend returns at most this many rows per query, so a chart cannot have more points. */
export const MAX_POINTS = 1000;

const DAY_MS = 86_400_000;

export function daysBetween(from: string, to: string): number {
  return Math.round((Date.parse(to) - Date.parse(from)) / DAY_MS) + 1;
}

export function pointsFor(granularity: Granularity, from: string, to: string): number {
  const days = daysBetween(from, to);
  return granularity === "day" ? days : granularity === "week" ? Math.ceil(days / 7) + 1 : Math.ceil(days / 28) + 1;
}

/** Finest grain that stays readable: about a year of days, about eight years of weeks, months beyond. */
export function resolveGranularity(filters: Filters): Granularity {
  if (filters.granularity !== "auto") return filters.granularity;
  const days = daysBetween(filters.from, filters.to);
  return days <= 400 ? "day" : days <= 2900 ? "week" : "month";
}

const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;

function dateLiteral(value: string): string {
  // Dates go into the SQL text, so only a strict ISO date is ever let through.
  if (!ISO_DATE.test(value)) throw new Error(`not a date: ${value}`);
  return `DATE '${value}'`;
}

function textLiteral(value: string): string {
  return `'${value.replace(/'/g, "''")}'`;
}

/**
 * One query feeds all the line charts and the tiles, so they cannot disagree with each other.
 * Columns: bucket, share, share_excl_long, outage_mw, capacity_mw, units_offline, units_listed.
 *
 * Buckets are a ratio of sums over the bucket, the same definition as the daily metric;
 * averaging daily percentages would weight a low-capacity summer day like a winter one.
 *
 * `detail` picks the source: the generator-grain fact (needed for a facility filter, and only
 * readable by roles cleared for detail) or the national metric dataset.
 */
export function trendSql(filters: Filters, detail: boolean): string {
  const grain = resolveGranularity(filters);
  const range = `period BETWEEN ${dateLiteral(filters.from)} AND ${dateLiteral(filters.to)}`;
  const daily = detail
    ? `SELECT period,
           sum(capacity_mw) AS capacity_mw,
           sum(outage_mw) AS outage_mw,
           coalesce(sum(capacity_mw) FILTER (WHERE full_outage_streak_days >= 365), 0) AS long_mw,
           count(*) FILTER (WHERE is_full_outage) AS units_offline,
           count(*) AS units_listed
    FROM fact_generator_outage
    WHERE ${range}${filters.facility ? ` AND facility_id = ${textLiteral(filters.facility)}` : ""}
    GROUP BY period`
    : `SELECT period, capacity_mw, outage_mw, long_outage_capacity_mw AS long_mw,
           units_fully_offline AS units_offline, units_reporting AS units_listed
    FROM metric_fleet_offline_daily
    WHERE has_data AND ${range}`;
  return `WITH daily AS (
    ${daily}
)
SELECT strftime(date_trunc('${grain}', period), '%Y-%m-%d') AS bucket,
       round(100 * sum(outage_mw) / nullif(sum(capacity_mw), 0), 2) AS share,
       round(100 * sum(outage_mw - long_mw) / nullif(sum(capacity_mw - long_mw), 0), 2) AS share_excl_long,
       round(avg(outage_mw), 1) AS outage_mw,
       round(avg(capacity_mw), 1) AS capacity_mw,
       round(avg(units_offline), 2) AS units_offline,
       round(avg(units_listed), 2) AS units_listed
FROM daily
GROUP BY 1
ORDER BY 1`;
}

/**
 * Ranking for the bar chart: who accounts for the capacity offline in the range.
 * Whole fleet: by facility. One facility selected: by its generating units.
 * Unit is GW-days (1,000 MW offline for one day).
 */
export function rankingSql(filters: Filters): string {
  const range = `g.period BETWEEN ${dateLiteral(filters.from)} AND ${dateLiteral(filters.to)}`;
  if (filters.facility) {
    return `SELECT 'Unit ' || g.generator_id AS label, round(sum(g.outage_mw) / 1000, 1) AS gw_days
FROM fact_generator_outage g
WHERE ${range} AND g.facility_id = ${textLiteral(filters.facility)}
GROUP BY g.generator_id
ORDER BY gw_days DESC, label`;
  }
  return `SELECT f.facility_name AS label, round(sum(g.outage_mw) / 1000, 1) AS gw_days
FROM fact_generator_outage g
JOIN dim_facility f USING (facility_id)
WHERE ${range}
GROUP BY f.facility_name
HAVING sum(g.outage_mw) > 0
ORDER BY gw_days DESC, label
LIMIT 10`;
}

export const FACILITIES_SQL = "SELECT facility_id, facility_name, is_active FROM dim_facility ORDER BY facility_name";

/** Latest and earliest day the user can pick, from whichever dataset the role can read. */
export const RANGE_SQL =
  "SELECT strftime(min(period), '%Y-%m-%d'), strftime(max(period), '%Y-%m-%d') FROM metric_fleet_offline_daily WHERE has_data";

const num = (value: Cell) => (typeof value === "number" ? value : null);

/**
 * Turns the trend rows into one list of points per chart, all sharing the same x positions,
 * which is what lets the charts share a crosshair.
 *
 * A bucket with no row (EIA published nothing, or the selected facility was not listed) is put
 * back as an empty point, so every chart shows a gap there instead of joining the neighbours.
 */
export function toSeries(rows: Cell[][], grain: Granularity): { dates: string[]; columns: (number | null)[][] } {
  const byDate = new Map(rows.map((row) => [String(row[0]), row.slice(1).map(num)]));
  let dates = rows.map((row) => String(row[0]));
  if (dates.length > 1) {
    const filled: string[] = [];
    const last = dates[dates.length - 1];
    for (let date = dates[0]; date <= last; date = nextBucket(date, grain)) {
      filled.push(date);
    }
    dates = filled;
  }
  const width = rows[0] ? rows[0].length - 1 : 0;
  const empty = Array.from({ length: width }, () => null);
  return { dates, columns: dates.map((date) => byDate.get(date) ?? empty) };
}

/** The bucket after this one: next day, same weekday next week, or first day of the next month. */
function nextBucket(date: string, grain: Granularity): string {
  if (grain === "month") {
    const [year, month] = date.split("-").map(Number);
    return month === 12 ? `${year + 1}-01-01` : `${year}-${String(month + 1).padStart(2, "0")}-01`;
  }
  return new Date(Date.parse(date) + (grain === "week" ? 7 : 1) * DAY_MS).toISOString().slice(0, 10);
}

export function pointsOf(series: { dates: string[]; columns: (number | null)[][] }, indexes: number[]): Point[] {
  return series.dates.map((date, i) => ({ date, values: indexes.map((k) => series.columns[i][k]) }));
}

export function isoDaysBefore(date: string, days: number): string {
  return new Date(Date.parse(date) - days * DAY_MS).toISOString().slice(0, 10);
}
