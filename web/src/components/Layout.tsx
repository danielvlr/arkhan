import { NavLink, Outlet } from "react-router-dom";
import { api } from "../api";
import { useAuth } from "../auth";
import { useAsync } from "../useAsync";
import { Failure, Loading } from "./States";
import { StatusBanner } from "./StatusBanner";

export function Layout() {
  const { session, logout } = useAuth();
  const datasets = useAsync(() => api.datasets(), [session?.user.username]);
  const user = session!.user;

  return (
    <div className="app">
      <aside className="sidebar">
        <h1>Outage Explorer</h1>
        <nav aria-label="Main">
          <NavLink to="/insight">Dashboard</NavLink>
          <NavLink to="/query">SQL</NavLink>
          {user.canRefresh && <NavLink to="/refresh">Refresh data</NavLink>}
        </nav>
        <h2>Datasets</h2>
        <nav aria-label="Datasets">
          {datasets.loading && <Loading />}
          {datasets.error && <Failure error={datasets.error} onRetry={datasets.reload} />}
          {datasets.data?.length === 0 && <p className="state">No datasets available to you.</p>}
          {datasets.data?.map((dataset) => (
            <NavLink key={dataset.name} to={`/datasets/${dataset.name}`} title={dataset.description}>
              {dataset.name}
              {!dataset.available && <span className="badge">no data</span>}
            </NavLink>
          ))}
        </nav>
        <div className="whoami">
          <div>
            <strong>{user.username}</strong> <span className="badge">{user.role}</span>
          </div>
          <button type="button" className="link" onClick={logout}>
            Sign out
          </button>
        </div>
      </aside>
      <main>
        <StatusBanner />
        <Outlet context={{ datasets: datasets.data ?? [] }} />
      </main>
    </div>
  );
}
