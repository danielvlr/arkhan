import { describe, expect, it } from "vitest";
import { MAX_POINTS, pointsFor, rankingSql, resolveGranularity, toSeries, trendSql, type Filters } from "../insightQuery";

const base: Filters = { from: "2026-01-01", to: "2026-12-07", granularity: "auto", facility: "" };

describe("granularity", () => {
  it("picks the finest grain that stays readable", () => {
    expect(resolveGranularity(base)).toBe("day");
    expect(resolveGranularity({ ...base, from: "2021-12-08" })).toBe("week");
    expect(resolveGranularity({ ...base, from: "2007-01-01" })).toBe("month");
    expect(resolveGranularity({ ...base, from: "2007-01-01", granularity: "week" })).toBe("week");
  });

  it("knows when a grain would exceed the backend row limit", () => {
    expect(pointsFor("day", "2007-01-01", "2026-12-07")).toBeGreaterThan(MAX_POINTS);
    expect(pointsFor("week", "2007-01-01", "2026-12-07")).toBeGreaterThan(MAX_POINTS);
    expect(pointsFor("month", "2007-01-01", "2026-12-07")).toBeLessThan(MAX_POINTS);
  });
});

describe("sql", () => {
  it("reads the national dataset for a role without detail access", () => {
    const sql = trendSql(base, false);
    expect(sql).toContain("FROM metric_fleet_offline_daily");
    expect(sql).not.toContain("fact_generator_outage");
    expect(sql).toContain("date_trunc('day'");
  });

  it("puts the same range and facility in the trend and in the ranking", () => {
    const filters = { ...base, facility: "46" };
    for (const sql of [trendSql(filters, true), rankingSql(filters)]) {
      expect(sql).toContain("BETWEEN DATE '2026-01-01' AND DATE '2026-12-07'");
      expect(sql).toContain("facility_id = '46'");
    }
  });

  it("quotes a facility value and refuses anything that is not a date", () => {
    expect(trendSql({ ...base, facility: "4' OR '1'='1" }, true)).toContain("facility_id = '4'' OR ''1''=''1'");
    expect(() => trendSql({ ...base, from: "2026-01-01' --" }, true)).toThrow("not a date");
  });
});

describe("series", () => {
  it("puts back a day with no row as an empty point at daily grain", () => {
    const series = toSeries([["2026-11-25", 9.1, 8.4], ["2026-11-27", 7.4, 6.6]], "day");
    expect(series.dates).toEqual(["2026-11-25", "2026-11-26", "2026-11-27"]);
    expect(series.columns[1]).toEqual([null, null]);
    expect(series.columns[2]).toEqual([7.4, 6.6]);
  });

  it("keeps the gap at weekly and monthly grain too", () => {
    // Palisades was not listed between mid-2022 and late 2025: those months must stay empty
    expect(toSeries([["2026-01-01", 1], ["2026-03-01", 2]], "month").dates).toEqual(["2026-01-01", "2026-02-01", "2026-03-01"]);
    expect(toSeries([["2025-12-01", 1], ["2026-02-01", 2]], "month").columns[1]).toEqual([null]);
    expect(toSeries([["2026-11-16", 1], ["2026-11-30", 2]], "week").dates).toEqual(["2026-11-16", "2026-11-23", "2026-11-30"]);
  });
});
