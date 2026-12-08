import { useState, type KeyboardEvent } from "react";
import { useOutletContext } from "react-router-dom";
import { api, ApiError, type Cell, type Dataset, type QueryResult } from "../api";
import { useAuth } from "../auth";
import { DataTable } from "../components/DataTable";
import { Empty, Failure } from "../components/States";

const HISTORY_SIZE = 10;

function historyKey(username: string) {
  return `outage-explorer.history.${username}`;
}

function loadHistory(username: string): string[] {
  try {
    return JSON.parse(localStorage.getItem(historyKey(username)) ?? "[]") as string[];
  } catch {
    return [];
  }
}

function csvCell(value: Cell): string {
  if (value === null) return "";
  const text = String(value);
  return /[",\n]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}

function downloadCsv(result: QueryResult) {
  const lines = [result.columns.map((c) => csvCell(c.name)).join(","), ...result.rows.map((row) => row.map(csvCell).join(","))];
  const url = URL.createObjectURL(new Blob([lines.join("\n")], { type: "text/csv" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = "query-result.csv";
  link.click();
  URL.revokeObjectURL(url);
}

export function QueryPage() {
  const { session } = useAuth();
  const username = session!.user.username;
  const { datasets } = useOutletContext<{ datasets: Dataset[] }>();
  const [sql, setSql] = useState(
    "SELECT period, capacity_mw, outage_mw, offline_share_pct\nFROM metric_fleet_offline_daily\nORDER BY period DESC\nLIMIT 30",
  );
  const [result, setResult] = useState<QueryResult | null>(null);
  const [error, setError] = useState<ApiError | null>(null);
  const [running, setRunning] = useState(false);
  const [history, setHistory] = useState<string[]>(() => loadHistory(username));

  async function run() {
    if (running || !sql.trim()) return;
    setRunning(true);
    setError(null);
    try {
      setResult(await api.query(sql));
      const next = [sql, ...history.filter((entry) => entry !== sql)].slice(0, HISTORY_SIZE);
      setHistory(next);
      // History is a convenience kept in this browser only; losing it must never break the page.
      try {
        localStorage.setItem(historyKey(username), JSON.stringify(next));
      } catch {
        /* storage unavailable */
      }
    } catch (e) {
      setResult(null);
      setError(e instanceof ApiError ? e : new ApiError(0, "ERROR", String(e)));
    } finally {
      setRunning(false);
    }
  }

  function onKeyDown(event: KeyboardEvent<HTMLTextAreaElement>) {
    if (event.key === "Enter" && (event.ctrlKey || event.metaKey)) {
      event.preventDefault();
      void run();
    }
  }

  return (
    <section>
      <header className="page-header">
        <h2>SQL</h2>
        <p className="muted">
          One read-only <code>SELECT</code> over the datasets you can access. Results are capped; Ctrl+Enter runs.
        </p>
      </header>

      <div className="chips" aria-label="Datasets you can query">
        {datasets.map((dataset) => (
          <button key={dataset.name} type="button" className="chip" title={`Insert ${dataset.name}`} onClick={() => setSql(`${sql}${sql.endsWith(" ") || sql.endsWith("\n") ? "" : " "}${dataset.name}`)}>
            {dataset.name}
          </button>
        ))}
      </div>

      <label className="sr-only" htmlFor="sql">
        SQL statement
      </label>
      <textarea id="sql" value={sql} onChange={(e) => setSql(e.target.value)} onKeyDown={onKeyDown} rows={8} spellCheck={false} />
      <div className="actions">
        <button type="button" onClick={() => void run()} disabled={running || !sql.trim()}>
          {running ? "Running…" : "Run"}
        </button>
        {result && result.rowCount > 0 && (
          <button type="button" className="secondary" onClick={() => downloadCsv(result)}>
            Export CSV
          </button>
        )}
        {history.length > 0 && (
          <label className="history">
            History
            <select value="" onChange={(e) => e.target.value && setSql(e.target.value)}>
              <option value="">Recent queries…</option>
              {history.map((entry) => (
                <option key={entry} value={entry}>
                  {entry.replace(/\s+/g, " ").slice(0, 90)}
                </option>
              ))}
            </select>
          </label>
        )}
      </div>

      {error && (error.forbidden ? <Failure error={error} /> : (
        <div className="state state-error" role="alert">
          <strong>{error.code}</strong>
          <pre>{error.message}</pre>
        </div>
      ))}

      {result && (
        <div>
          <p className="muted" role="status">
            {result.rowCount.toLocaleString("en-US")} rows in {result.elapsedMs} ms
            {result.datasets.length > 0 && <> · read {result.datasets.join(", ")}</>}
          </p>
          {result.truncated && (
            <div className="state state-warning" role="alert">
              Only the first {result.maxRows.toLocaleString("en-US")} rows are shown. Add a filter, an aggregate or a LIMIT to see
              the rest.
            </div>
          )}
          {result.rowCount === 0 ? (
            <Empty>The query returned no rows.</Empty>
          ) : (
            <DataTable columns={result.columns} rows={result.rows} caption="Query result" />
          )}
        </div>
      )}
    </section>
  );
}
