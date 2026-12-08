import type { ReactNode } from "react";
import type { ApiError } from "../api";

export function Loading({ what = "Loading" }: { what?: string }) {
  return (
    <p className="state" role="status">
      {what}…
    </p>
  );
}

export function Empty({ children }: { children: ReactNode }) {
  return <p className="state">{children}</p>;
}

/** One place that turns a failed call into words: "not allowed" is not shown as a generic error. */
export function Failure({ error, onRetry }: { error: ApiError; onRetry?: () => void }) {
  if (error.forbidden) {
    return (
      <div className="state state-denied" role="alert">
        <strong>Not allowed.</strong> {error.message}
      </div>
    );
  }
  return (
    <div className="state state-error" role="alert">
      <strong>{error.code === "UNREACHABLE" ? "Cannot reach the server." : "Something went wrong."}</strong>{" "}
      {error.message}
      {onRetry && (
        <>
          {" "}
          <button type="button" className="link" onClick={onRetry}>
            Try again
          </button>
        </>
      )}
    </div>
  );
}
