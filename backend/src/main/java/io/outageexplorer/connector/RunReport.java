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

    /**
     * {@code reportedTotal} is what the API's {@code response.total} claimed, summed over windows;
     * {@code fetched} is what it actually delivered. They differ on the facility route.
     */
    public record RouteReport(
            String dataset,
            boolean ok,
            String error,
            LocalDate requestedStart,
            LocalDate requestedEnd,
            long fetched,
            long reportedTotal,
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
            LocalDate watermark) {}
}
