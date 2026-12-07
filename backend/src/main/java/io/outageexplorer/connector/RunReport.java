package io.outageexplorer.connector;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * What one connector run did. Persisted as a line of {@code _meta/runs.jsonl} and returned to
 * the caller, so "did the refresh succeed?" (US-06) has a factual answer.
 */
public record RunReport(
        String runId, String mode, Instant startedAt, Instant finishedAt, Status status, List<RouteReport> routes) {

    public enum Status {
        /** Every route loaded. */
        SUCCESS,
        /** Some routes loaded, some failed. Stored data is consistent per route but grains may be out of step. */
        PARTIAL,
        /** Nothing loaded. Stored data is exactly as it was before the run. */
        FAILED
    }

    public record RouteReport(
            String dataset,
            boolean ok,
            String error,
            LocalDate requestedStart,
            long fetched,
            long valid,
            long rejected,
            Map<String, Long> rejectReasons,
            long duplicateKeys,
            long outageAboveCapacity,
            long missingPercentOutage,
            long rowsBefore,
            long inserted,
            long updated,
            long rowsAfter,
            LocalDate watermark) {

        static RouteReport failed(Route route, LocalDate requestedStart, String error, long rowsStored,
                LocalDate watermark) {
            return new RouteReport(route.datasetName(), false, error, requestedStart, 0, 0, 0, Map.of(), 0, 0, 0,
                    rowsStored, 0, 0, rowsStored, watermark);
        }
    }
}
