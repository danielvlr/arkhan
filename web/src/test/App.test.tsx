import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { saveSession, type Role } from "../api";
import { App } from "../App";
import { AuthProvider } from "../auth";

type Handler = (init: RequestInit | undefined, url: string) => { status?: number; body: unknown };

const NATIONAL = {
  name: "metric_fleet_offline_daily",
  title: "Fleet capacity offline, daily",
  description: "Share of fleet capacity offline.",
  sensitivity: "NATIONAL",
  grain: "one row per calendar day",
  available: true,
  rowCount: 7281,
  columns: [
    { name: "period", type: "DATE", description: "Calendar day." },
    { name: "offline_share_pct", type: "DOUBLE", description: "The metric." },
  ],
  filterByPeriod: true,
  filterByFacility: false,
  metric: { name: "Share", column: "offline_share_pct", definition: "100 * outage / capacity.", caveats: ["Seasonal denominator."] },
};
const DETAIL = { ...NATIONAL, name: "fact_generator_outage", title: "Generator outages, daily", sensitivity: "DETAIL", filterByFacility: true, metric: undefined };

const calls: { url: string; init?: RequestInit }[] = [];

/** Replaces fetch with a table of path -> response. A path nobody listed fails the test loudly. */
function backend(routes: Record<string, Handler>) {
  vi.stubGlobal("fetch", async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, init });
    const key = Object.keys(routes).find((path) => url === path || url.startsWith(`${path}?`));
    if (!key && url === "/api/status") {
      // every signed-in page asks for the service status; quiet unless a test says otherwise
      return new Response(JSON.stringify({ alerts: [] }), { status: 200 });
    }
    if (!key) throw new Error(`unexpected request to ${url}`);
    const { status = 200, body } = routes[key](init, url);
    return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
  });
}

function signedIn(role: Role) {
  saveSession({
    token: `token-of-${role}`,
    expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
    user: { username: role.toLowerCase(), role, canRefresh: role === "ADMIN" },
  });
}

function open(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <AuthProvider>
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
}

const forbidden = (message: string) => ({ status: 403, body: { error: { code: "FORBIDDEN", message } } });
const queryOk = { body: { columns: [], rows: [], rowCount: 0, truncated: false, maxRows: 1000, elapsedMs: 1, datasets: [] } };

beforeEach(() => {
  calls.length = 0;
});

describe("signing in", () => {
  it("sends anyone without a session to the login page", () => {
    backend({});
    open("/datasets/fact_generator_outage");

    expect(screen.getByRole("heading", { name: "Outage Explorer" })).toBeInTheDocument();
    expect(screen.getByLabelText("Password")).toBeInTheDocument();
    expect(calls).toHaveLength(0); // nothing was asked of the backend without a token
  });

  it("logs in, keeps the session and returns to the page that was asked for", async () => {
    backend({
      "/api/auth/login": () => ({
        body: { token: "t-123", expiresAt: new Date(Date.now() + 3_600_000).toISOString(), user: { username: "analyst", role: "ANALYST", canRefresh: false } },
      }),
      "/api/datasets": () => ({ body: [NATIONAL, DETAIL] }),
      "/api/query": () => queryOk,
    });
    open("/query");

    await userEvent.type(screen.getByLabelText("Username"), "analyst");
    await userEvent.type(screen.getByLabelText("Password"), "analyst-demo");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByRole("heading", { name: "SQL" })).toBeInTheDocument();
    expect(JSON.parse(String(calls[0].init?.body))).toEqual({ username: "analyst", password: "analyst-demo" });
    expect(sessionStorage.getItem("outage-explorer.session")).toContain("t-123");
    const datasetCall = calls.find((call) => call.url === "/api/datasets")!;
    expect(new Headers(datasetCall.init?.headers).get("Authorization")).toBe("Bearer t-123");
  });

  it("shows the server's message when the credentials are wrong", async () => {
    backend({ "/api/auth/login": () => ({ status: 401, body: { error: { code: "INVALID_CREDENTIALS", message: "Wrong username or password" } } }) });
    open("/login");

    await userEvent.type(screen.getByLabelText("Username"), "analyst");
    await userEvent.type(screen.getByLabelText("Password"), "nope");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("Wrong username or password");
    expect(sessionStorage.getItem("outage-explorer.session")).toBeNull();
  });

  it("drops the session and returns to login when the backend rejects the token", async () => {
    signedIn("ANALYST");
    backend({
      "/api/datasets": () => ({ status: 401, body: { error: { code: "UNAUTHENTICATED", message: "expired" } } }),
      "/api/query": () => queryOk,
    });
    open("/query");

    expect(await screen.findByLabelText("Password")).toBeInTheDocument();
    expect(sessionStorage.getItem("outage-explorer.session")).toBeNull();
  });
});

describe("what each role sees", () => {
  it("lists exactly the datasets the backend returned and hides Refresh from a Viewer", async () => {
    signedIn("VIEWER");
    backend({ "/api/datasets": () => ({ body: [NATIONAL] }), "/api/query": () => queryOk });
    open("/query");

    const datasets = within(await screen.findByRole("navigation", { name: "Datasets" }));
    expect(await datasets.findByRole("link", { name: "metric_fleet_offline_daily" })).toBeInTheDocument();
    expect(datasets.queryByRole("link", { name: /fact_generator_outage/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Refresh data" })).not.toBeInTheDocument();
  });

  it("shows a 'not allowed' state, not a generic error, when a Viewer opens a detail dataset by URL", async () => {
    signedIn("VIEWER");
    const denied = forbidden("Your role (VIEWER) does not have access to dataset 'fact_generator_outage'");
    backend({
      "/api/datasets/fact_generator_outage/rows": () => denied,
      "/api/datasets/fact_generator_outage": () => denied,
      "/api/datasets": () => ({ body: [NATIONAL] }),
    });
    open("/datasets/fact_generator_outage");

    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Not allowed.");
    expect(alert).toHaveTextContent("does not have access");
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  it("explains itself when a non-admin types the refresh URL, without calling the backend", async () => {
    signedIn("ANALYST");
    backend({ "/api/datasets": () => ({ body: [NATIONAL, DETAIL] }) });
    open("/refresh");

    expect(await screen.findByRole("alert")).toHaveTextContent("Only an Admin can refresh the data.");
    expect(calls.some((call) => call.url.startsWith("/api/refresh"))).toBe(false);
  });

  it("lets an Admin start a refresh and shows the outcome when the job finishes", async () => {
    signedIn("ADMIN");
    const job = { id: "j1", mode: "INCREMENTAL", requestedBy: "admin", startedAt: new Date().toISOString() };
    let listed: unknown[] = [];
    backend({
      "/api/datasets": () => ({ body: [NATIONAL, DETAIL] }),
      "/api/refresh": (init) => {
        if (init?.method === "POST") {
          listed = [
            {
              ...job,
              status: "SUCCEEDED",
              finishedAt: new Date().toISOString(),
              message: "Data refreshed",
              load: { status: "SUCCESS", routes: [{ dataset: "national", ok: true, fetched: 30, rejected: 0, inserted: 1, updated: 0, rowsAfter: 7281, watermark: "2026-12-08" }] },
              model: { rows: {}, issuesByCheck: { missing_day: 1 } },
            },
          ];
          return { status: 202, body: { ...job, status: "RUNNING" } };
        }
        return { body: listed };
      },
    });
    open("/refresh");

    await userEvent.click(await screen.findByRole("button", { name: "Refresh (incremental)" }));

    expect(await screen.findByRole("heading", { name: "Succeeded" })).toBeInTheDocument();
    expect(screen.getByText("Data refreshed")).toBeInTheDocument();
    expect(screen.getByRole("cell", { name: "2026-12-08" })).toBeInTheDocument();
    const post = calls.find((call) => call.init?.method === "POST")!;
    expect(JSON.parse(String(post.init?.body))).toEqual({ mode: "incremental" });
  });
});

describe("dataset table", () => {
  it("asks the backend for each page and sends the filters as typed", async () => {
    signedIn("ANALYST");
    const page = (n: number, url: string) => ({
      body: {
        dataset: DETAIL.name,
        columns: DETAIL.columns,
        rows: [[`2024-01-0${n + 1}`, 5.5]],
        page: n,
        size: 50,
        totalRows: url.includes("facility=46") ? 1 : 120,
        totalPages: url.includes("facility=46") ? 1 : 3,
      },
    });
    backend({
      "/api/datasets/fact_generator_outage/rows": (_init, url) => page(Number(new URL(url, "http://x").searchParams.get("page")), url),
      "/api/datasets/fact_generator_outage": () => ({ body: DETAIL }),
      "/api/datasets": () => ({ body: [NATIONAL, DETAIL] }),
    });
    open("/datasets/fact_generator_outage");

    expect(await screen.findByText("Page 1 of 3 · 120 rows")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Next" }));
    expect(await screen.findByText("Page 2 of 3 · 120 rows")).toBeInTheDocument();
    expect(screen.getByRole("cell", { name: "2024-01-02" })).toBeInTheDocument();

    await userEvent.type(screen.getByLabelText("Facility id"), "46");
    await userEvent.type(screen.getByLabelText("From"), "2024-01-01");
    await userEvent.click(screen.getByRole("button", { name: "Apply" }));

    expect(await screen.findByText("Page 1 of 1 · 1 rows")).toBeInTheDocument();
    const last = calls.filter((call) => call.url.includes("/rows?")).at(-1)!.url;
    expect(last).toContain("page=0");
    expect(last).toContain("facility=46");
    expect(last).toContain("from=2024-01-01");
  });

  it("says so when the filters match nothing", async () => {
    signedIn("ANALYST");
    backend({
      "/api/datasets/fact_generator_outage/rows": () => ({ body: { dataset: DETAIL.name, columns: DETAIL.columns, rows: [], page: 0, size: 50, totalRows: 0, totalPages: 0 } }),
      "/api/datasets/fact_generator_outage": () => ({ body: DETAIL }),
      "/api/datasets": () => ({ body: [NATIONAL, DETAIL] }),
    });
    open("/datasets/fact_generator_outage");

    expect(await screen.findByText("No rows match these filters.")).toBeInTheDocument();
  });
});

describe("SQL box", () => {
  it("runs the statement and shows the rows, with a warning when the result was cut", async () => {
    signedIn("ANALYST");
    backend({
      "/api/datasets": () => ({ body: [NATIONAL, DETAIL] }),
      "/api/query": () => ({
        body: { columns: [{ name: "n", type: "BIGINT" }], rows: [[42]], rowCount: 1, truncated: true, maxRows: 1000, elapsedMs: 7, datasets: ["dim_facility"] },
      }),
    });
    open("/query");

    const box = await screen.findByLabelText("SQL statement");
    await userEvent.clear(box);
    await userEvent.type(box, "SELECT count(*) AS n FROM dim_facility");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));

    expect(await screen.findByRole("cell", { name: "42" })).toBeInTheDocument();
    expect(screen.getByText(/Only the first 1,000 rows are shown/)).toBeInTheDocument();
    const sent = calls.find((call) => call.url === "/api/query")!;
    expect(JSON.parse(String(sent.init?.body))).toEqual({ sql: "SELECT count(*) AS n FROM dim_facility" });
  });

  it("shows the backend's error and clears the previous result", async () => {
    signedIn("ANALYST");
    let attempt = 0;
    backend({
      "/api/datasets": () => ({ body: [NATIONAL, DETAIL] }),
      "/api/query": () =>
        attempt++ === 0
          ? { body: { columns: [{ name: "n", type: "BIGINT" }], rows: [[42]], rowCount: 1, truncated: false, maxRows: 1000, elapsedMs: 7, datasets: [] } }
          : { status: 400, body: { error: { code: "INVALID_SQL", message: "Only SELECT statements are allowed" } } },
    });
    open("/query");

    await userEvent.click(await screen.findByRole("button", { name: "Run" }));
    expect(await screen.findByRole("cell", { name: "42" })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Run" }));

    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("INVALID_SQL");
    expect(alert).toHaveTextContent("Only SELECT statements are allowed");
    await waitFor(() => expect(screen.queryByRole("cell", { name: "42" })).not.toBeInTheDocument());
  });

  it("shows 'not allowed' when the query touches a dataset the role cannot read", async () => {
    signedIn("VIEWER");
    backend({
      "/api/datasets": () => ({ body: [NATIONAL] }),
      "/api/query": () => forbidden("Your role (VIEWER) does not have access to dataset 'dim_facility'"),
    });
    open("/query");

    await userEvent.click(await screen.findByRole("button", { name: "Run" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("Not allowed.");
  });
});

describe("dashboard", () => {
  const sqlOf = (init?: RequestInit) => JSON.parse(String(init?.body)).sql as string;
  const sent = () => calls.filter((call) => call.url === "/api/query").map((call) => sqlOf(call.init));
  const result = (rows: unknown[][], columns = ["bucket", "share", "share_excl_long", "outage_mw", "capacity_mw", "units_offline", "units_listed"]) => ({
    body: { columns: columns.map((name) => ({ name, type: "DOUBLE" })), rows, rowCount: rows.length, truncated: false, maxRows: 1000, elapsedMs: 1, datasets: [] },
  });

  /** A backend that answers the dashboard's four kinds of query by looking at the SQL. */
  function dashboardBackend(datasets: unknown[]) {
    backend({
      "/api/datasets/metric_fleet_offline_daily": () => ({ body: NATIONAL }),
      "/api/datasets": () => ({ body: datasets }),
      "/api/query": (init) => {
        const sql = sqlOf(init);
        if (sql.includes("min(period)")) return result([["2007-01-01", "2026-12-07"]], ["min", "max"]);
        if (sql.includes("FROM dim_facility ORDER BY")) return result([["46", "Browns Ferry", true], ["628", "Crystal River", false]], ["facility_id", "facility_name", "is_active"]);
        if (sql.includes("gw_days")) return result([["Browns Ferry", 120.5], ["Vogtle", 80]], ["label", "gw_days"]);
        return result([["2026-12-05", 8.4, 7.6, 8400, 100000, 7, 95], ["2026-12-07", 7.47, 6.71, 7476, 100056.7, 7, 95]]);
      },
    });
  }

  it("draws every chart from one query and keeps the gap where a day was not published", async () => {
    signedIn("VIEWER");
    dashboardBackend([NATIONAL]);
    open("/insight");

    const charts = await screen.findAllByRole("img", { name: /Line chart/ });
    expect(charts).toHaveLength(4);
    // 2026-12-06 has no row: each line is two separate points, never a segment drawn across the gap
    for (const chart of charts) {
      const line = chart.querySelector("path")!.getAttribute("d")!;
      expect(line.match(/M/g)).toHaveLength(2);
      expect(line).not.toContain("L");
    }
    expect(screen.getByText("7.47%")).toBeInTheDocument();
    expect(sent().filter((sql) => sql.includes("date_trunc"))).toHaveLength(1);
  });

  it("gives a Viewer the national source only: no facility filter, no ranking, no detail tables in the SQL", async () => {
    signedIn("VIEWER");
    dashboardBackend([NATIONAL]);
    open("/insight");

    await screen.findAllByRole("img", { name: /Line chart/ });
    expect(screen.queryByLabelText("Facility")).not.toBeInTheDocument();
    expect(screen.queryByText(/Facilities with the most capacity offline/)).not.toBeInTheDocument();
    for (const sql of sent()) {
      expect(sql).toContain("metric_fleet_offline_daily");
      expect(sql).not.toMatch(/fact_generator_outage|dim_facility|fact_facility_outage/);
    }
  });

  it("applies one change of filter to every chart, the ranking included", async () => {
    signedIn("ANALYST");
    dashboardBackend([NATIONAL, DETAIL, { ...DETAIL, name: "dim_facility" }]);
    open("/insight");

    await screen.findByText("Facilities with the most capacity offline (GW-days in range)");
    calls.length = 0;
    await userEvent.selectOptions(screen.getByLabelText("Facility"), "46");

    expect(await screen.findByText("Capacity offline by unit of Browns Ferry (GW-days in range)")).toBeInTheDocument();
    let queries = sent();
    expect(queries).toHaveLength(2); // the trend and the ranking, nothing else
    for (const sql of queries) {
      expect(sql).toContain("facility_id = '46'");
      expect(sql).toContain("BETWEEN DATE '2025-12-08' AND DATE '2026-12-07'");
    }

    calls.length = 0;
    await userEvent.click(screen.getByRole("button", { name: "5 years" }));
    await waitFor(() => expect(sent()).toHaveLength(2));
    queries = sent();
    for (const sql of queries) {
      expect(sql).toContain("facility_id = '46'"); // the facility filter survived the range change
      expect(sql).toContain("BETWEEN DATE '2021-12-09' AND DATE '2026-12-07'");
    }
    expect(queries.find((sql) => sql.includes("date_trunc"))).toContain("date_trunc('week'");
    expect(screen.getAllByRole("img", { name: /Line chart/ })).toHaveLength(4);
  });

  it("refuses a granularity that would exceed the row limit instead of drawing a cut-off chart", async () => {
    signedIn("VIEWER");
    dashboardBackend([NATIONAL]);
    open("/insight");

    await screen.findAllByRole("img", { name: /Line chart/ });
    await userEvent.click(screen.getByRole("button", { name: "All" }));

    const daily = within(screen.getByLabelText("Granularity")).getByRole("option", { name: "Daily" }) as HTMLOptionElement;
    expect(daily.disabled).toBe(true);
    expect((within(screen.getByLabelText("Granularity")).getByRole("option", { name: "Weekly" }) as HTMLOptionElement).disabled).toBe(true);
    expect((within(screen.getByLabelText("Granularity")).getByRole("option", { name: "Monthly" }) as HTMLOptionElement).disabled).toBe(false);
  });
});

describe("status banner", () => {
  it("shows what the backend says the user should know", async () => {
    signedIn("ADMIN");
    backend({
      "/api/status": () => ({ body: { dataThrough: "2026-12-01", alerts: [{ level: "error", code: "REFRESH_FAILED", message: "The last refresh failed: EIA_API_KEY is not set." }] } }),
      "/api/datasets": () => ({ body: [NATIONAL] }),
      "/api/query": () => queryOk,
    });
    open("/query");

    expect(await screen.findByText(/The last refresh failed: EIA_API_KEY is not set/)).toBeInTheDocument();
  });
});
