import { useEffect, useState } from "react";
import { api, ApiError, type RefreshJob } from "../api";
import { useAuth } from "../auth";
import { Failure, Loading } from "../components/States";

const POLL_MS = 1500;

function duration(job: RefreshJob): string {
  const end = job.finishedAt ? new Date(job.finishedAt).getTime() : Date.now();
  return `${Math.max(0, Math.round((end - new Date(job.startedAt).getTime()) / 1000))} s`;
}

export function RefreshPage() {
  const { session } = useAuth();
  const [jobs, setJobs] = useState<RefreshJob[] | null>(null);
  const [error, setError] = useState<ApiError | null>(null);
  const [starting, setStarting] = useState(false);
  const allowed = session!.user.canRefresh;

  const running = jobs?.some((job) => job.status === "RUNNING") ?? false;

  async function load() {
    try {
      setJobs(await api.refreshJobs());
      setError(null);
    } catch (e) {
      setError(e instanceof ApiError ? e : new ApiError(0, "ERROR", String(e)));
    }
  }

  useEffect(() => {
    if (allowed) void load();
  }, [allowed]);

  // While a job is running, ask again every so often; stop as soon as none is.
  useEffect(() => {
    if (!running) return;
    const timer = setInterval(() => void load(), POLL_MS);
    return () => clearInterval(timer);
  }, [running]);

  async function start(mode: "incremental" | "full") {
    setStarting(true);
    try {
      await api.startRefresh(mode);
      await load();
    } catch (e) {
      setError(e instanceof ApiError ? e : new ApiError(0, "ERROR", String(e)));
    } finally {
      setStarting(false);
    }
  }

  if (!allowed) {
    // The link is hidden for non-admins, but the URL can still be typed. The backend refuses
    // the calls regardless; this is only so the page explains itself instead of erroring.
    return <Failure error={new ApiError(403, "FORBIDDEN", "Only an Admin can refresh the data.")} />;
  }

  const latest = jobs?.[0];

  return (
    <section>
      <header className="page-header">
        <h2>Refresh data</h2>
        <p className="muted">
          Loads from the EIA API, rebuilds the model and reloads what queries see. Incremental re-reads the last 30 days; full
          re-reads the whole history (about two minutes).
        </p>
      </header>

      <div className="actions">
        <button type="button" disabled={running || starting} onClick={() => void start("incremental")}>
          Refresh (incremental)
        </button>
        <button type="button" className="secondary" disabled={running || starting} onClick={() => void start("full")}>
          Full reload
        </button>
      </div>

      {error && <Failure error={error} onRetry={() => void load()} />}
      {!jobs && !error && <Loading what="Loading refresh history" />}
      {jobs && jobs.length === 0 && <p className="state">No refresh has been run since the service started.</p>}

      {latest && (
        <div className={`job job-${latest.status.toLowerCase()}`} role="status" aria-live="polite">
          <h3>
            {latest.status === "RUNNING" ? "Running…" : latest.status === "SUCCEEDED" ? "Succeeded" : latest.status === "PARTIAL" ? "Partly succeeded" : "Failed"}
          </h3>
          <p>
            {latest.mode.toLowerCase()} refresh started by {latest.requestedBy} at {new Date(latest.startedAt).toLocaleString()} ·{" "}
            {duration(latest)}
          </p>
          {latest.message && <p>{latest.message}</p>}
          {latest.load && latest.load.routes.length > 0 && (
            <table className="data">
              <thead>
                <tr>
                  <th scope="col">Route</th>
                  <th scope="col">Result</th>
                  <th scope="col" className="num">Fetched</th>
                  <th scope="col" className="num">Rejected</th>
                  <th scope="col" className="num">New</th>
                  <th scope="col" className="num">Changed</th>
                  <th scope="col" className="num">Stored</th>
                  <th scope="col">Latest day</th>
                </tr>
              </thead>
              <tbody>
                {latest.load.routes.map((route) => (
                  <tr key={route.dataset}>
                    <td>{route.dataset}</td>
                    <td>{route.ok ? "ok" : `failed: ${route.error}`}</td>
                    <td className="num">{route.fetched.toLocaleString("en-US")}</td>
                    <td className="num">{route.rejected.toLocaleString("en-US")}</td>
                    <td className="num">{route.inserted.toLocaleString("en-US")}</td>
                    <td className="num">{route.updated.toLocaleString("en-US")}</td>
                    <td className="num">{route.rowsAfter.toLocaleString("en-US")}</td>
                    <td>{route.watermark ?? "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {latest.model && (
            <p className="muted">
              Data-quality findings after rebuild:{" "}
              {Object.entries(latest.model.issuesByCheck).map(([check, n]) => `${check} ${n}`).join(", ") || "none"}
            </p>
          )}
        </div>
      )}

      {jobs && jobs.length > 1 && (
        <details>
          <summary>Earlier runs ({jobs.length - 1})</summary>
          <ul>
            {jobs.slice(1).map((job) => (
              <li key={job.id}>
                {new Date(job.startedAt).toLocaleString()} · {job.mode.toLowerCase()} · {job.status.toLowerCase()} · {duration(job)}
                {job.message ? ` · ${job.message}` : ""}
              </li>
            ))}
          </ul>
        </details>
      )}
    </section>
  );
}
