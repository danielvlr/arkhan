import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError } from "./api";

export interface AsyncState<T> {
  data: T | null;
  error: ApiError | null;
  loading: boolean;
  reload: () => void;
}

/**
 * Runs an async loader whenever `deps` change and exposes loading / error / data.
 * A response that arrives after the inputs changed again is ignored, so a slow first request
 * cannot overwrite the result of a faster second one.
 */
export function useAsync<T>(loader: () => Promise<T>, deps: unknown[]): AsyncState<T> {
  const [state, setState] = useState<{ data: T | null; error: ApiError | null; loading: boolean }>({
    data: null,
    error: null,
    loading: true,
  });
  const [tick, setTick] = useState(0);
  const latest = useRef(0);

  useEffect(() => {
    const call = ++latest.current;
    setState((previous) => ({ ...previous, loading: true, error: null }));
    loader()
      .then((data) => {
        if (call === latest.current) setState({ data, error: null, loading: false });
      })
      .catch((error: unknown) => {
        if (call !== latest.current) return;
        const apiError = error instanceof ApiError ? error : new ApiError(0, "ERROR", String(error));
        setState({ data: null, error: apiError, loading: false });
      });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, tick]);

  const reload = useCallback(() => setTick((value) => value + 1), []);
  return { ...state, reload };
}
