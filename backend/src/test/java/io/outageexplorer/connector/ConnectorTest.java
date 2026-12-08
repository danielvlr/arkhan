package io.outageexplorer.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.outageexplorer.connector.RunReport.RouteReport;
import io.outageexplorer.connector.RunReport.Status;
import io.outageexplorer.connector.StubEia.Reply;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.kafka.test.condition.EmbeddedKafkaCondition;
import org.springframework.kafka.test.context.EmbeddedKafka;

/**
 * End-to-end runs of the connector against a stub EIA that paginates like the real one, with the
 * requests and results really travelling through Kafka: an in-JVM broker started for this class.
 */
@EmbeddedKafka(brokerProperties = "group.initial.rebalance.delay.ms=0")
class ConnectorTest {

    @TempDir
    Path dataDir;

    private StubEia stub;
    private final Map<Route, List<String>> source = new EnumMap<>(Route.class);
    private final Map<Route, Integer> forcedStatus = new EnumMap<>(Route.class);
    private List<String> metadataColumns = List.of("capacity", "outage", "percentOutage");
    private ParquetStore store;

    @BeforeEach
    void setUp() {
        stub = new StubEia().respondWith(this::serve);
        store = new ParquetStore(dataDir);
        // 3 days x (1 national, 2 facilities, 3 generators): generators 1+2 belong to facility 46.
        for (Route route : Route.values()) {
            source.put(route, new ArrayList<>());
        }
        for (String day : List.of("2024-01-01", "2024-01-02", "2024-01-03")) {
            source.get(Route.NATIONAL).add(row(day, null, null, "3400", "500"));
            source.get(Route.FACILITY).add(row(day, "204", null, "1065", "0"));
            source.get(Route.FACILITY).add(row(day, "46", null, "2335", "500"));
            source.get(Route.GENERATOR).add(row(day, "204", "1", "1065", "0"));
            source.get(Route.GENERATOR).add(row(day, "46", "1", "1100", "500"));
            source.get(Route.GENERATOR).add(row(day, "46", "2", "1235", "0"));
        }
    }

    @AfterEach
    void tearDown() {
        stub.close();
    }

    private static String row(String day, String facility, String generator, String capacity, String outage) {
        StringBuilder json = new StringBuilder("{\"period\":\"" + day + "\"");
        if (facility != null) {
            json.append(",\"facility\":\"").append(facility).append("\",\"facilityName\":\"Plant ").append(facility)
                    .append("\"");
        }
        if (generator != null) {
            json.append(",\"generator\":\"").append(generator).append("\"");
        }
        return json.append(",\"capacity\":").append(capacity == null ? "null" : "\"" + capacity + "\"")
                .append(",\"outage\":\"").append(outage).append("\",\"percentOutage\":\"0\"")
                .append(",\"capacity-units\":\"megawatts\",\"outage-units\":\"megawatts\"}").toString();
    }

    /** Applies start / offset / length the way the EIA API does. */
    private Reply serve(String uri) {
        Route route = null;
        for (Route candidate : Route.values()) {
            if (uri.contains("/" + candidate.apiPath() + "/")) {
                route = candidate;
            }
        }
        if (forcedStatus.containsKey(route)) {
            return Reply.status(forcedStatus.get(route), "{\"error\":\"forced failure\"}");
        }
        if (!uri.contains("/data/")) {
            return Reply.ok(metadata(route));
        }
        String start = param(uri, "start");
        String end = param(uri, "end");
        List<String> matching = source.get(route).stream()
                .filter(r -> start == null || r.substring(11, 21).compareTo(start) >= 0)
                .filter(r -> end == null || r.substring(11, 21).compareTo(end) <= 0).toList();
        int offset = Integer.parseInt(param(uri, "offset"));
        int length = Integer.parseInt(param(uri, "length"));
        List<String> page = matching.subList(Math.min(offset, matching.size()),
                Math.min(offset + length, matching.size()));
        return Reply.ok("{\"response\":{\"total\":\"" + matching.size() + "\",\"data\":[" + String.join(",", page)
                + "]}}");
    }

    private String metadata(Route route) {
        List<String> days = source.get(route).stream().map(r -> r.substring(11, 21)).sorted().toList();
        String facets = route == Route.NATIONAL ? "" : route == Route.FACILITY ? "{\"id\":\"facility\"}"
                : "{\"id\":\"facility\"},{\"id\":\"generator\"}";
        String columns = metadataColumns.stream().map(c -> "\"" + c + "\":{\"units\":\"megawatts\"}")
                .collect(java.util.stream.Collectors.joining(","));
        return "{\"response\":{\"facets\":[" + facets + "],\"data\":{" + columns + "},\"startPeriod\":\""
                + days.get(0) + "\",\"endPeriod\":\"" + days.get(days.size() - 1) + "\"}}";
    }

    private static String param(String uri, String name) {
        Matcher m = Pattern.compile("[?&]" + name + "=([^&]*)").matcher(uri);
        return m.find() ? m.group(1) : null;
    }

    /** Each test gets its own topics, so nothing one test leaves on a topic can reach another. */
    private final String topicPrefix = "t" + System.nanoTime();

    private Connector connector(double maxRejectRatio) {
        return connector(maxRejectRatio, EmbeddedKafkaCondition.getBroker().getBrokersAsString());
    }

    private Connector connector(double maxRejectRatio, String bootstrapServers) {
        ConnectorConfig config = new ConnectorConfig("test-key-123", stub.baseUrl(), dataDir, 2, 2,
                Duration.ofMillis(1), Duration.ZERO, Duration.ofSeconds(5), 1, maxRejectRatio, 3, bootstrapServers,
                topicPrefix, Duration.ofSeconds(60));
        return new Connector(config, new EiaClient(config, d -> { }), store,
                Clock.fixed(Instant.parse("2024-01-04T06:00:00Z"), ZoneOffset.UTC));
    }

    private static RouteReport route(RunReport report, Route route) {
        return report.routes().stream().filter(r -> r.dataset().equals(route.datasetName())).findFirst().orElseThrow();
    }

    @Test
    void fullRunLoadsAllThreeRoutesAcrossPages() throws Exception {
        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(store.count(Route.NATIONAL)).isEqualTo(3);
        assertThat(store.count(Route.FACILITY)).isEqualTo(6);
        assertThat(store.count(Route.GENERATOR)).isEqualTo(9);
        RouteReport generator = route(report, Route.GENERATOR);
        assertThat(generator.fetched()).isEqualTo(9);
        assertThat(generator.inserted()).isEqualTo(9);
        assertThat(generator.watermark()).isEqualTo(LocalDate.parse("2024-01-03"));

        String runLog = Files.readString(dataDir.resolve("_meta/runs.jsonl"));
        assertThat(runLog.lines()).hasSize(1);
        assertThat(runLog).contains("\"status\":\"SUCCESS\"", "\"watermark\":\"2024-01-03\"", report.runId());
        assertThat(runLog).doesNotContain("test-key-123");
    }

    @Test
    void runningTwiceDoesNotDuplicateOrRewrite() throws Exception {
        connector(0.01).run(Connector.Mode.FULL);
        byte[] before = Files.readAllBytes(store.partitionFile(Route.GENERATOR, 2024));

        RunReport second = connector(0.01).run(Connector.Mode.FULL);

        assertThat(second.status()).isEqualTo(Status.SUCCESS);
        assertThat(route(second, Route.GENERATOR).inserted()).isZero();
        assertThat(route(second, Route.GENERATOR).updated()).isZero();
        assertThat(store.count(Route.GENERATOR)).isEqualTo(9);
        assertThat(Files.readAllBytes(store.partitionFile(Route.GENERATOR, 2024))).isEqualTo(before);
        assertThat(Files.readString(dataDir.resolve("_meta/runs.jsonl")).lines()).hasSize(2);
    }

    @Test
    void incrementalRunStartsFromWatermarkMinusLookbackAndPicksUpRevisionsAndNewDays() {
        connector(0.01).run(Connector.Mode.FULL);
        // EIA revises the last stored day and publishes a new one.
        List<String> national = source.get(Route.NATIONAL);
        national.set(2, row("2024-01-03", null, null, "3400", "900"));
        national.add(row("2024-01-04", null, null, "3400", "0"));

        RunReport report = connector(0.01).run(Connector.Mode.INCREMENTAL);

        RouteReport nationalReport = route(report, Route.NATIONAL);
        // lookback is 1 day in this test: watermark 2024-01-03 -> start 2024-01-02
        assertThat(nationalReport.requestedStart()).isEqualTo(LocalDate.parse("2024-01-02"));
        assertThat(nationalReport.fetched()).isEqualTo(3);
        assertThat(nationalReport.updated()).isEqualTo(1);
        assertThat(nationalReport.inserted()).isEqualTo(1);
        assertThat(nationalReport.watermark()).isEqualTo(LocalDate.parse("2024-01-04"));
        assertThat(store.count(Route.NATIONAL)).isEqualTo(4);
        assertThat(stub.requests()).filteredOn(u -> u.contains("us-nuclear-outages")).last().asString()
                .contains("start=2024-01-02");
    }

    @Test
    void incrementalRunOnEmptyStoreFallsBackToFullHistory() {
        RunReport report = connector(0.01).run(Connector.Mode.INCREMENTAL);

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        // nothing stored, so it starts at the first period the route's metadata advertises
        assertThat(route(report, Route.NATIONAL).requestedStart()).isEqualTo(LocalDate.parse("2024-01-01"));
        assertThat(store.count(Route.GENERATOR)).isEqualTo(9);
    }

    @Test
    void badCredentialsAbortTheRunBeforeTouchingAnything() {
        for (Route route : Route.values()) {
            forcedStatus.put(route, 403);
        }

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(stub.requests()).hasSize(1); // the metadata call fails; no point asking the other routes
        assertThat(report.routes()).allMatch(r -> !r.ok());
        assertThat(report.routes().get(0).error()).contains("403");
        assertThat(report.routes().get(1).error()).startsWith("skipped:");
        assertThat(Files.exists(dataDir.resolve("raw"))).isFalse();
    }

    @Test
    void oneRouteFailingLeavesItsDataUntouchedAndReportsPartial() throws Exception {
        connector(0.01).run(Connector.Mode.FULL);
        byte[] facilityBefore = Files.readAllBytes(store.partitionFile(Route.FACILITY, 2024));
        forcedStatus.put(Route.FACILITY, 503);
        source.get(Route.GENERATOR).add(row("2024-01-04", "46", "1", "1100", "0"));

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(report.status()).isEqualTo(Status.PARTIAL);
        RouteReport facility = route(report, Route.FACILITY);
        assertThat(facility.ok()).isFalse();
        assertThat(facility.error()).contains("after 2 attempts").doesNotContain("test-key-123");
        assertThat(facility.rowsAfter()).isEqualTo(6);
        assertThat(Files.readAllBytes(store.partitionFile(Route.FACILITY, 2024))).isEqualTo(facilityBefore);
        assertThat(route(report, Route.GENERATOR).inserted()).isEqualTo(1);
    }

    @Test
    void tooManyBadRowsFailTheRouteAndStoreNothing() throws Exception {
        connector(0.01).run(Connector.Mode.FULL);
        source.get(Route.FACILITY).add(row("2024-01-04", "46", null, null, "0")); // null capacity
        source.get(Route.FACILITY).add(row("2024-01-04", "204", null, "1065", "0"));

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        RouteReport facility = route(report, Route.FACILITY);
        assertThat(report.status()).isEqualTo(Status.PARTIAL);
        assertThat(facility.ok()).isFalse();
        assertThat(facility.error()).contains("1 of 8 rows rejected", "invalid_capacity");
        assertThat(store.count(Route.FACILITY)).isEqualTo(6); // the good 2024-01-04 row was not stored either
        Path quarantine = dataDir.resolve("rejected/facility/" + report.runId() + "_2024-01-01.jsonl");
        assertThat(Files.readString(quarantine)).contains("\"reason\":\"invalid_capacity\"", "\"facility\":\"46\"");
    }

    @Test
    void aFewBadRowsUnderTheThresholdAreQuarantinedAndTheRestLoaded() {
        source.get(Route.FACILITY).add(row("2024-01-04", "46", null, null, "0"));

        RunReport report = connector(0.5).run(Connector.Mode.FULL);

        RouteReport facility = route(report, Route.FACILITY);
        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(facility.rejected()).isEqualTo(1);
        assertThat(facility.rejectReasons()).containsEntry("invalid_capacity", 1L);
        assertThat(facility.valid()).isEqualTo(6);
        assertThat(store.count(Route.FACILITY)).isEqualTo(6);
    }

    @Test
    void repeatedKeyInOneExtractKeepsTheLastOccurrenceAndIsCounted() {
        source.get(Route.NATIONAL).add(row("2024-01-03", null, null, "3400", "777"));

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        RouteReport national = route(report, Route.NATIONAL);
        assertThat(national.duplicateKeys()).isEqualTo(1);
        assertThat(store.count(Route.NATIONAL)).isEqualTo(3);
    }

    @Test
    void qualitySummaryCountsOutageAboveCapacity() {
        source.get(Route.GENERATOR).add(row("2024-01-04", "46", "1", "1100", "1200"));

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(route(report, Route.GENERATOR).outageAboveCapacity()).isEqualTo(1);
        assertThat(store.count(Route.GENERATOR)).isEqualTo(10);
    }

    @Test
    void historyIsExtractedAndMergedInCalendarYearWindows() {
        source.get(Route.NATIONAL).add(0, row("2022-12-31", null, null, "3400", "0"));
        source.get(Route.NATIONAL).add(1, row("2023-06-15", null, null, "3400", "100"));

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(route(report, Route.NATIONAL).fetched()).isEqualTo(5);
        assertThat(store.count(Route.NATIONAL)).isEqualTo(5);
        assertThat(stub.requests()).filteredOn(u -> u.contains("us-nuclear-outages/data"))
                .anyMatch(u -> u.contains("start=2022-12-31&end=2022-12-31"))
                .anyMatch(u -> u.contains("start=2023-01-01&end=2023-12-31"))
                .anyMatch(u -> u.contains("start=2024-01-01&end=2024-01-03"));
    }

    @Test
    void aFailingWindowDoesNotDiscardTheWindowsThatSucceeded() {
        source.get(Route.NATIONAL).add(0, row("2023-06-15", null, null, "3400", "100"));
        source.get(Route.NATIONAL).add(row("2024-01-04", null, null, null, "0")); // bad row in the 2024 window

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        RouteReport national = route(report, Route.NATIONAL);
        assertThat(national.ok()).isFalse();
        assertThat(national.error()).contains("window 2024-01-01..2024-01-04", "1 of 2 windows stored");
        assertThat(store.count(Route.NATIONAL)).isEqualTo(1);
        assertThat(national.rowsAfter()).isEqualTo(1);
    }

    @Test
    void fromAndToOverrideTheExtractionRange() {
        RunReport report = connector(0.01).run(Connector.Mode.FULL, LocalDate.parse("2024-01-02"),
                LocalDate.parse("2024-01-02"));

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(store.count(Route.GENERATOR)).isEqualTo(3);
        assertThat(route(report, Route.GENERATOR).requestedEnd()).isEqualTo(LocalDate.parse("2024-01-02"));
    }

    @Test
    void routeFailsBeforeReadingDataWhenMetadataDropsAColumnWeNeed() {
        metadataColumns = List.of("capacity", "percentOutage");

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(route(report, Route.NATIONAL).error()).contains("data column outage", "schema changed");
        assertThat(stub.requests()).noneMatch(u -> u.contains("/data/"));
    }

    @Test
    void failsBeforeCallingEiaWhenKafkaIsNotReachable() {
        assertThatThrownBy(() -> connector(0.01, "127.0.0.1:1").run(Connector.Mode.FULL))
                .isInstanceOf(IngestKafka.KafkaUnavailableException.class)
                .hasMessageContaining("Kafka is not reachable at 127.0.0.1:1");
        assertThat(stub.requests()).isEmpty();
        assertThat(Files.exists(dataDir.resolve("raw"))).isFalse();
    }

    @Test
    void messagesLeftOnTheTopicsByAnotherRunAreIgnored() throws Exception {
        // What a run that died would leave behind: a request nobody answered, and a result
        // carrying rows, both under a run id that is not ours.
        IngestKafka kafka = new IngestKafka(new ConnectorConfig("k", stub.baseUrl(), dataDir, 2, 2, Duration.ofMillis(1),
                Duration.ZERO, Duration.ofSeconds(5), 1, 0.01, 3,
                EmbeddedKafkaCondition.getBroker().getBrokersAsString(), topicPrefix, Duration.ofSeconds(60)));
        kafka.ensureTopics();
        try (var producer = kafka.producer()) {
            producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(kafka.requestsTopic(), "dead|NATIONAL|1999-01-01",
                    "{\"runId\":\"dead\",\"route\":\"NATIONAL\",\"start\":\"1999-01-01\",\"end\":\"1999-12-31\"}")).get();
            producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(kafka.resultsTopic(), "dead|NATIONAL|1999-01-01",
                    "{\"type\":\"BATCH\",\"runId\":\"dead\",\"route\":\"NATIONAL\",\"start\":\"1999-01-01\",\"end\":\"1999-12-31\","
                            + "\"rows\":[{\"period\":\"1999-01-01\",\"capacityMw\":1,\"outageMw\":1}]}")).get();
            producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(kafka.requestsTopic(), "junk", "not json")).get();
        }

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(store.count(Route.NATIONAL)).isEqualTo(3); // the 1999 row was not stored
        assertThat(stub.requests()).noneMatch(u -> u.contains("1999"));
    }

    @Test
    void windowsOfAllRoutesAreExtractedByParallelWorkers() {
        // 5 years x 3 routes = 15 windows, with every EIA data call held until three of them are
        // in flight at once. With a single worker this would never be released and the run
        // would time out; with the configured three workers it completes.
        for (int year = 2019; year <= 2023; year++) {
            source.get(Route.NATIONAL).add(0, row(year + "-06-01", null, null, "3400", "0"));
            source.get(Route.FACILITY).add(0, row(year + "-06-01", "46", null, "2335", "0"));
            source.get(Route.GENERATOR).add(0, row(year + "-06-01", "46", "1", "1100", "0"));
        }
        java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger peak = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch threeAtOnce = new java.util.concurrent.CountDownLatch(3);
        stub.respondWith(uri -> {
            if (!uri.contains("/data/")) {
                return serve(uri);
            }
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            threeAtOnce.countDown();
            try {
                threeAtOnce.await(20, java.util.concurrent.TimeUnit.SECONDS);
                return serve(uri);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Reply.status(500, "interrupted");
            } finally {
                inFlight.decrementAndGet();
            }
        });

        RunReport report = connector(0.01).run(Connector.Mode.FULL);

        assertThat(report.status()).isEqualTo(Status.SUCCESS);
        assertThat(peak.get()).isGreaterThanOrEqualTo(3);
        assertThat(store.count(Route.NATIONAL)).isEqualTo(8);
        assertThat(store.count(Route.GENERATOR)).isEqualTo(14);
        assertThat(store.partitions(Route.FACILITY)).containsExactly(2019, 2020, 2021, 2022, 2023, 2024);
    }
}
