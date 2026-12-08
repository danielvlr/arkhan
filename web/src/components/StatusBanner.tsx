import { api } from "../api";
import { useAsync } from "../useAsync";

/**
 * What the user should know before trusting the screen: stale data, a failed refresh,
 * data-quality errors. The backend decides which of these each role is told about.
 * If the status call itself fails the banner stays silent; the pages report their own errors.
 */
export function StatusBanner() {
  const status = useAsync(() => api.status(), []);
  if (!status.data || status.data.alerts.length === 0) return null;
  return (
    <div className="banner" role="status" aria-label="Service status">
      {status.data.alerts.map((alert) => (
        <div key={alert.code} className={`state ${alert.level === "error" ? "state-error" : "state-warning"}`}>
          <strong>{alert.level === "error" ? "Attention." : "Note."}</strong> {alert.message}
        </div>
      ))}
    </div>
  );
}
