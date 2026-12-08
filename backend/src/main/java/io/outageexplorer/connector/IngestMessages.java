package io.outageexplorer.connector;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * What travels on the two ingestion topics.
 *
 * <pre>
 *   <prefix>.extract.requests   one message per (route, window): "go and fetch this from EIA"
 *   <prefix>.extract.results    what came back for a window: BATCH..., then DONE or FAILED
 * </pre>
 *
 * Every message of a window carries the same key ({@link #windowKey}), so Kafka keeps them in
 * one partition and in order: the batches of a window always arrive before its DONE.
 */
public final class IngestMessages {

    private IngestMessages() {}

    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /** A unit of extraction work: one route, one calendar-year window (or part of one). */
    public record ExtractRequest(String runId, Route route, LocalDate start, LocalDate end) {}

    public enum ResultType {
        /** Up to {@link #BATCH_ROWS} validated rows of the window. */
        BATCH,
        /** The window was read completely; carries the counts the batches must add up to. */
        DONE,
        /** The window could not be read. Nothing of it may be stored. */
        FAILED
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExtractResult(
            ResultType type,
            String runId,
            Route route,
            LocalDate start,
            LocalDate end,
            /** BATCH: the rows. */
            List<OutageRow> rows,
            /** DONE: totals for the whole window. */
            WindowStats stats,
            /** FAILED: why. */
            String error,
            /** FAILED: true when EIA rejected the credentials, which dooms every other window too. */
            Boolean authFailure) {}

    public record WindowStats(long fetched, long reportedTotal, long validRows, long duplicateKeys,
            Map<String, Long> rejectReasons, List<JsonNode> rejectedRows) {}

    /** Small enough that a batch stays well under Kafka's default 1 MB message limit. */
    static final int BATCH_ROWS = 2000;

    static String windowKey(String runId, Route route, LocalDate start) {
        return runId + "|" + route.name() + "|" + start;
    }
}
