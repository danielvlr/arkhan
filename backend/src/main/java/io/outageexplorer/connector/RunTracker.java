package io.outageexplorer.connector;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The state of one run: which windows were requested, and what became of each.
 *
 * <p>The topics carry the work; this object is how the thread that started the run finds out
 * that the work is finished. Workers and the loader report into it from their own threads, so
 * every method is synchronized.
 */
final class RunTracker {

    enum Outcome { PENDING, STORED, FAILED }

    /** Counters for one route, summed over its windows as they are stored. */
    static final class RouteTally {
        long fetched;
        long reportedTotal;
        long valid;
        long rejected;
        final Map<String, Long> rejectReasons = new TreeMap<>();
        long duplicateKeys;
        long outageAboveCapacity;
        long missingPercent;
        long inserted;
        long updated;
        int windows;
        int windowsStored;
        String firstError;
    }

    private final String runId;
    private final Map<String, Outcome> windows = new LinkedHashMap<>();
    private final Map<Route, RouteTally> tallies = new EnumMap<>(Route.class);
    private String abortReason;

    RunTracker(String runId) {
        this.runId = runId;
        for (Route route : Route.values()) {
            tallies.put(route, new RouteTally());
        }
    }

    String runId() {
        return runId;
    }

    synchronized void expect(Route route, LocalDate start) {
        windows.put(IngestMessages.windowKey(runId, route, start), Outcome.PENDING);
        tallies.get(route).windows++;
    }

    /** True when the window belongs to this run and has not been settled yet (guards against redelivery). */
    synchronized boolean isPending(Route route, LocalDate start) {
        return windows.get(IngestMessages.windowKey(runId, route, start)) == Outcome.PENDING;
    }

    synchronized RouteTally tally(Route route) {
        return tallies.get(route);
    }

    synchronized void stored(Route route, LocalDate start) {
        if (settle(route, start, Outcome.STORED)) {
            tallies.get(route).windowsStored++;
        }
    }

    synchronized void failed(Route route, LocalDate start, LocalDate end, String error) {
        if (settle(route, start, Outcome.FAILED)) {
            RouteTally tally = tallies.get(route);
            if (tally.firstError == null) {
                tally.firstError = "window " + start + ".." + end + ": " + error;
            }
        }
    }

    private boolean settle(Route route, LocalDate start, Outcome outcome) {
        String key = IngestMessages.windowKey(runId, route, start);
        if (windows.get(key) != Outcome.PENDING) {
            return false;
        }
        windows.put(key, outcome);
        notifyAll();
        return true;
    }

    /** Stops the wait: the run cannot succeed (bad credentials). Pending windows stay unsettled. */
    synchronized void abort(String reason) {
        if (abortReason == null) {
            abortReason = reason;
            notifyAll();
        }
    }

    synchronized String abortReason() {
        return abortReason;
    }

    synchronized boolean aborted() {
        return abortReason != null;
    }

    /** Blocks until every expected window is settled, the run is aborted, or the timeout passes. */
    synchronized boolean await(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (abortReason == null && windows.containsValue(Outcome.PENDING)) {
            long remainingMs = (deadline - System.nanoTime()) / 1_000_000;
            if (remainingMs <= 0) {
                return false;
            }
            wait(remainingMs);
        }
        return true;
    }

    synchronized List<String> pending() {
        List<String> keys = new ArrayList<>();
        windows.forEach((key, outcome) -> {
            if (outcome == Outcome.PENDING) {
                keys.add(key);
            }
        });
        return keys;
    }
}
