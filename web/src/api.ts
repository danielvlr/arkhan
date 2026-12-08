// Everything the UI knows about the backend lives in this file: paths, shapes, and how a
// failure is represented. Components never call fetch directly.

export type Role = "VIEWER" | "ANALYST" | "ADMIN";

export interface User {
  username: string;
  role: Role;
  canRefresh: boolean;
}

export interface Session {
  token: string;
  expiresAt: string;
  user: User;
}

export interface Column {
  name: string;
  type: string;
  description?: string;
}

export interface Metric {
  name: string;
  column: string;
  definition: string;
  caveats: string[];
}

export interface Dataset {
  name: string;
  title: string;
  description: string;
  sensitivity: "NATIONAL" | "DETAIL";
  grain: string;
  available: boolean;
  rowCount?: number;
  columns: Column[];
  filterByPeriod: boolean;
  filterByFacility: boolean;
  metric?: Metric;
}

export type Cell = string | number | boolean | null;

export interface Page {
  dataset: string;
  columns: Column[];
  rows: Cell[][];
  page: number;
  size: number;
  totalRows: number;
  totalPages: number;
}

export interface QueryResult {
  columns: Column[];
  rows: Cell[][];
  rowCount: number;
  truncated: boolean;
  maxRows: number;
  elapsedMs: number;
  datasets: string[];
}

export interface RouteReport {
  dataset: string;
  ok: boolean;
  error?: string;
  fetched: number;
  rejected: number;
  inserted: number;
  updated: number;
  rowsAfter: number;
  watermark?: string;
}

export interface RefreshJob {
  id: string;
  status: "RUNNING" | "SUCCEEDED" | "PARTIAL" | "FAILED";
  mode: string;
  requestedBy: string;
  startedAt: string;
  finishedAt?: string;
  message?: string;
  load?: { status: string; routes: RouteReport[] };
  model?: { rows: Record<string, number>; issuesByCheck: Record<string, number> };
}

export interface ServiceStatus {
  dataThrough?: string;
  dataAgeDays?: number;
  loadedAt?: string;
  alerts: { level: "error" | "warning"; code: string; message: string }[];
}

/** A failed call. `status` 0 means the backend could not be reached at all. */
export class ApiError extends Error {
  constructor(
    public readonly status: number,
    public readonly code: string,
    message: string,
  ) {
    super(message);
  }

  get forbidden() {
    return this.status === 403;
  }
}

const SESSION_KEY = "outage-explorer.session";
/** Fired when the backend rejects our token, so the app can send the user back to login. */
export const UNAUTHORIZED_EVENT = "outage-explorer:unauthorized";

export function loadSession(): Session | null {
  try {
    const raw = sessionStorage.getItem(SESSION_KEY);
    if (!raw) return null;
    const session = JSON.parse(raw) as Session;
    return new Date(session.expiresAt).getTime() > Date.now() ? session : null;
  } catch {
    return null;
  }
}

export function saveSession(session: Session | null) {
  // sessionStorage: survives a reload, ends with the tab. The token is a bearer credential,
  // so it is not written anywhere longer-lived than that.
  if (session) sessionStorage.setItem(SESSION_KEY, JSON.stringify(session));
  else sessionStorage.removeItem(SESSION_KEY);
}

async function request<T>(path: string, init: RequestInit = {}, authenticated = true): Promise<T> {
  const headers = new Headers(init.headers);
  if (init.body) headers.set("Content-Type", "application/json");
  if (authenticated) {
    const session = loadSession();
    if (session) headers.set("Authorization", `Bearer ${session.token}`);
  }
  let response: Response;
  try {
    response = await fetch(path, { ...init, headers });
  } catch {
    throw new ApiError(0, "UNREACHABLE", "The server could not be reached. Is the backend running?");
  }
  if (response.ok) {
    return (await response.json()) as T;
  }
  let code = "ERROR";
  let message = `Request failed (${response.status})`;
  try {
    const body = await response.json();
    if (body?.error?.code) {
      code = body.error.code;
      message = body.error.message ?? message;
    }
  } catch {
    // not JSON (for example a proxy error page): keep the generic message
  }
  if (response.status === 401 && authenticated) {
    saveSession(null);
    window.dispatchEvent(new Event(UNAUTHORIZED_EVENT));
  }
  throw new ApiError(response.status, code, message);
}

export const api = {
  async login(username: string, password: string): Promise<Session> {
    const result = await request<{ token: string; expiresAt: string; user: User }>(
      "/api/auth/login",
      { method: "POST", body: JSON.stringify({ username, password }) },
      false,
    );
    return { token: result.token, expiresAt: result.expiresAt, user: result.user };
  },

  datasets: () => request<Dataset[]>("/api/datasets"),

  dataset: (name: string) => request<Dataset>(`/api/datasets/${encodeURIComponent(name)}`),

  rows(name: string, params: { from?: string; to?: string; facility?: string; page: number; size: number }) {
    const query = new URLSearchParams({ page: String(params.page), size: String(params.size) });
    if (params.from) query.set("from", params.from);
    if (params.to) query.set("to", params.to);
    if (params.facility) query.set("facility", params.facility);
    return request<Page>(`/api/datasets/${encodeURIComponent(name)}/rows?${query}`);
  },

  query: (sql: string) => request<QueryResult>("/api/query", { method: "POST", body: JSON.stringify({ sql }) }),

  status: () => request<ServiceStatus>("/api/status"),

  startRefresh: (mode: "incremental" | "full") =>
    request<RefreshJob>("/api/refresh", { method: "POST", body: JSON.stringify({ mode }) }),

  refreshJob: (id: string) => request<RefreshJob>(`/api/refresh/${encodeURIComponent(id)}`),

  refreshJobs: () => request<RefreshJob[]>("/api/refresh"),
};
