package ledgerline.harness.nemesis;

import static ledgerline.harness.topology.TopologyFixture.result;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import eu.rekawek.toxiproxy.model.Toxic;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import ledgerline.checker.CheckReport;
import ledgerline.client.Outcome;
import ledgerline.harness.nemesis.Nemesis.ActiveFault;
import ledgerline.harness.schedule.FaultEntry;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.topology.HarnessTopology;
import ledgerline.harness.topology.Link;
import ledgerline.harness.topology.Target;
import ledgerline.harness.topology.TopologyFixture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every fault kind applied to the real topology, observed while active, then ended and observed
 * healed. The last test applies several at once and lets healAll clean up; the checker then passes.
 */
@Tag("harness-checks")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NemesisIT {

    @TempDir
    static Path dir;

    private static TopologyFixture fx;
    private static HarnessTopology topology;
    private static FaultLog log;
    private static Nemesis nemesis;
    private static final List<long[]> BURST_CALLS = new ArrayList<>();
    private static final long RUN_START = System.nanoTime();

    @BeforeAll
    static void start() {
        fx = new TopologyFixture(Map.of());
        topology = fx.topology;
        log = new FaultLog(dir.resolve("faults.jsonl"), () -> (System.nanoTime() - RUN_START) / 1_000_000);
        nemesis = new Nemesis(topology, new RecordingBursts(), log, 42L);
    }

    @AfterAll
    static void stop() {
        if (log != null) {
            log.close();
        }
        if (topology != null) {
            topology.close();
        }
    }

    @Test
    @Order(1)
    void killStopsTheProcessAndEndRestartsIt() {
        ActiveFault kill = nemesis.apply(entry(1000, FaultKind.KILL, "relay", 2000, Map.of()));
        assertThat(kill.applied()).isTrue();
        assertThat(topology.isRunning(Target.RELAY)).isFalse();

        nemesis.end(kill);
        assertThat(topology.isRunning(Target.RELAY)).isTrue();
        topology.awaitReady(Target.RELAY);
    }

    @Test
    @Order(2)
    void pauseFreezesTheProcessAndEndUnpausesIt() {
        ActiveFault pause = nemesis.apply(entry(2000, FaultKind.PAUSE, "consumer", 2000, Map.of()));
        assertThat(topology.isPaused(Target.CONSUMER)).isTrue();

        nemesis.end(pause);
        assertThat(topology.isPaused(Target.CONSUMER)).isFalse();
        topology.awaitReady(Target.CONSUMER);
    }

    @Test
    @Order(3)
    void latencyAddsJitteredDelayInTheChosenDirectionOnly() throws Exception {
        long baseline = medianHealthMs();
        ActiveFault latency = nemesis.apply(entry(3000, FaultKind.LATENCY, "client_api", 2000,
                Map.of("latencyMs", 400, "jitterMs", 20, "stream", "downstream")));
        List<? extends Toxic> toxics = topology.proxy(Link.CLIENT_API).toxics().getAll();
        assertThat(toxics).hasSize(1);
        assertThat(toxics.getFirst().getStream()).isEqualTo(ToxicDirection.DOWNSTREAM);
        long delayed = medianHealthMs();

        nemesis.end(latency);
        assertThat(topology.proxy(Link.CLIENT_API).toxics().getAll()).isEmpty();
        long after = medianHealthMs();
        result("nemesis", "latency 400 ms (jitter 20) downstream on client_api: baseline %d ms, active %d ms, "
                + "after end %d ms", baseline, delayed, after);
        assertThat(delayed).isBetween(370L, 700L);
        assertThat(after).isLessThan(100L);
    }

    @Test
    @Order(4)
    void timeoutAndResetPeerAreNamedToxicsInBothOrOneDirection() throws Exception {
        ActiveFault timeout = nemesis.apply(entry(4000, FaultKind.TIMEOUT, "api_pg", 2000,
                Map.of("timeoutMs", 1000, "stream", "both")));
        ActiveFault reset = nemesis.apply(entry(4000, FaultKind.RESET_PEER, "consumer_pg", 2000,
                Map.of("stream", "upstream")));
        assertThat(topology.proxy(Link.API_PG).toxics().getAll()).extracting(Toxic::getName)
                .containsExactlyInAnyOrder("timeout_4000_up", "timeout_4000_down");
        assertThat(topology.proxy(Link.CONSUMER_PG).toxics().getAll()).extracting(Toxic::getName)
                .containsExactly("reset_peer_4000_up");

        nemesis.end(timeout);
        nemesis.end(reset);
        assertThat(topology.proxy(Link.API_PG).toxics().getAll()).isEmpty();
        assertThat(topology.proxy(Link.CONSUMER_PG).toxics().getAll()).isEmpty();
    }

    @Test
    @Order(5)
    void downDisablesTheProxyUntilEnd() throws Exception {
        ActiveFault down = nemesis.apply(entry(5000, FaultKind.DOWN, "relay_kafka", 2000, Map.of()));
        assertThat(topology.proxy(Link.RELAY_KAFKA).isEnabled()).isFalse();
        CompletableFuture<Map<Outcome, Long>> running = fx.start(fx.workload(81L, "down", 50), 4);
        running.get();
        Thread.sleep(3000);
        assertThat(topology.unpublished()).as("nothing gets out with relay_kafka down").isPositive();

        nemesis.end(down);
        assertThat(topology.proxy(Link.RELAY_KAFKA).isEnabled()).isTrue();
        assertThat(topology.drain(() -> 0, Duration.ofSeconds(60))).isTrue();
    }

    @Test
    @Order(6)
    void burstsCallTheReplayerWithASeedFromTheEntryAndAreLoggedWithTheirResult() {
        ActiveFault dup = nemesis.apply(entry(6000, FaultKind.DUPLICATE_BURST, HarnessTopology.TOPIC, 0,
                Map.of("count", 25)));
        ActiveFault reorder = nemesis.apply(entry(6500, FaultKind.REORDER_BURST, HarnessTopology.TOPIC, 0,
                Map.of("count", 40)));

        assertThat(dup.applied()).isTrue();
        assertThat(reorder.applied()).isTrue();
        assertThat(nemesis.active()).isEmpty();
        assertThat(BURST_CALLS).containsExactly(new long[] {0, 42L ^ 6000, 25}, new long[] {1, 42L ^ 6500, 40});
    }

    @Test
    @Order(7)
    void aFaultThatCannotApplyIsLoggedWithItsErrorAndChangesNothing() {
        ActiveFault bad = nemesis.apply(entry(7000, FaultKind.LATENCY, "client_api", 2000, Map.of("stream", "both")));

        assertThat(bad.applied()).isFalse();
        assertThat(nemesis.active()).isEmpty();
        assertThat(log.anyError()).isTrue();
    }

    @Test
    @Order(8)
    void healAllEndsEverythingStillActiveSweepsAndSettles() throws Exception {
        CompletableFuture<Map<Outcome, Long>> running = fx.start(fx.workload(82L, "heal", 400), 8);
        nemesis.apply(entry(8000, FaultKind.KILL, "consumer", 5000, Map.of()));
        nemesis.apply(entry(8000, FaultKind.LATENCY, "client_api", 5000, Map.of("latencyMs", 100, "stream", "both")));
        nemesis.apply(entry(8000, FaultKind.DOWN, "relay_pg", 5000, Map.of()));
        // Something the nemesis does not know about, as a crash midway would leave it.
        topology.pause(Target.RELAY);
        topology.proxy(Link.CONSUMER_KAFKA).toxics().latency("stray", ToxicDirection.UPSTREAM, 50);

        long started = System.nanoTime();
        List<String> healErrors = nemesis.healAll(Duration.ofSeconds(5));
        long healMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(healErrors).isEmpty();
        assertThat(healMs).isGreaterThanOrEqualTo(5000);
        assertThat(nemesis.active()).isEmpty();
        for (Target target : Target.values()) {
            assertThat(topology.isRunning(target)).as(target + " running").isTrue();
            assertThat(topology.isPaused(target)).as(target + " paused").isFalse();
        }
        for (Link link : Link.values()) {
            assertThat(topology.proxy(link).isEnabled()).as(link + " enabled").isTrue();
            assertThat(topology.proxy(link).toxics().getAll()).as(link + " toxics").isEmpty();
        }
        running.get();
        assertThat(topology.drain(() -> 0, Duration.ofSeconds(120))).isTrue();
        CheckReport report = fx.check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
        result("nemesis", "healAll with 3 active faults and 2 stray ones took %d ms; %d events, all invariants pass",
                healMs, fx.published());
    }

    @Test
    @Order(9)
    void faultsJsonlHasAStartAndEndForEveryFaultInOrder() throws IOException {
        List<JsonNode> lines = new ArrayList<>();
        JsonMapper json = JsonMapper.builder().build();
        for (String line : Files.readAllLines(dir.resolve("faults.jsonl"))) {
            lines.add(json.readTree(line));
        }

        assertThat(lines).allSatisfy(l -> assertThat(l.propertyNames())
                .containsExactly("error", "kind", "params", "phase", "t", "target"));
        long previous = -1;
        for (JsonNode l : lines) {
            assertThat(l.get("t").asLong()).isGreaterThanOrEqualTo(previous);
            previous = l.get("t").asLong();
        }
        List<String> summary = lines.stream()
                .map(l -> l.get("kind").asString() + "/" + l.get("target").asString() + "/" + l.get("phase").asString()
                        + (l.get("error").isNull() ? "" : "/error"))
                .toList();
        assertThat(summary).containsExactly(
                "KILL/relay/start", "KILL/relay/end",
                "PAUSE/consumer/start", "PAUSE/consumer/end",
                "LATENCY/client_api/start", "LATENCY/client_api/end",
                "TIMEOUT/api_pg/start", "RESET_PEER/consumer_pg/start",
                "TIMEOUT/api_pg/end", "RESET_PEER/consumer_pg/end",
                "DOWN/relay_kafka/start", "DOWN/relay_kafka/end",
                "DUPLICATE_BURST/" + HarnessTopology.TOPIC + "/start", "DUPLICATE_BURST/" + HarnessTopology.TOPIC + "/end",
                "REORDER_BURST/" + HarnessTopology.TOPIC + "/start", "REORDER_BURST/" + HarnessTopology.TOPIC + "/end",
                "LATENCY/client_api/start/error",
                "KILL/consumer/start", "LATENCY/client_api/start", "DOWN/relay_pg/start",
                // Heal ends link faults before restarting processes.
                "LATENCY/client_api/end", "DOWN/relay_pg/end", "KILL/consumer/end");
        assertThat(lines.get(13).get("params").get("produced").asInt()).isEqualTo(25);
    }

    @Test
    @Order(10)
    void anApiRestartedWhileItsDatabaseLinkIsDownComesBackOnceTheLinkReturns() throws Exception {
        int before = lines().size();
        ActiveFault kill = nemesis.apply(entry(10000, FaultKind.KILL, "api", 2000, Map.of()));
        ActiveFault down = nemesis.apply(entry(10000, FaultKind.DOWN, "api_pg", 12000, Map.of()));
        CompletableFuture<Void> restart = CompletableFuture.runAsync(() -> nemesis.end(kill));
        Thread.sleep(12000);
        assertThat(restart).as("the api cannot be ready while its database link is down").isNotDone();

        long linkBack = System.nanoTime();
        nemesis.end(down);
        restart.get();
        long readyMs = (System.nanoTime() - linkBack) / 1_000_000;

        result("nemesis", "api killed with api_pg down for 12 s: ready %d ms after the link returned", readyMs);
        assertThat(readyMs).isLessThan(30000);
        assertThat(lines().subList(before, lines().size())).allSatisfy(l -> assertThat(l.get("error").isNull()).isTrue());
    }

    @Test
    @Order(11)
    void healAllRestoresLinksBeforeRestartingProcesses() throws Exception {
        int before = lines().size();
        nemesis.apply(entry(11000, FaultKind.KILL, "api", 5000, Map.of()));
        nemesis.apply(entry(11000, FaultKind.DOWN, "client_api", 5000, Map.of()));

        long started = System.nanoTime();
        List<String> errors = nemesis.healAll(Duration.ofSeconds(5));
        long healMs = (System.nanoTime() - started) / 1_000_000;

        result("nemesis", "healAll with the api killed and client_api down took %d ms", healMs);
        assertThat(errors).isEmpty();
        assertThat(healMs).isLessThan(30000);
        assertThat(lines().subList(before, lines().size())).allSatisfy(l -> assertThat(l.get("error").isNull()).isTrue());
        topology.awaitReady(Target.API);
    }

    @Test
    @Order(12)
    void aLinkFaultWithBadParametersAddsNoToxic() throws Exception {
        ActiveFault badJitter = nemesis.apply(entry(12000, FaultKind.LATENCY, "relay_pg", 2000,
                Map.of("latencyMs", 300, "jitterMs", "x", "stream", "both")));
        ActiveFault negative = nemesis.apply(entry(12001, FaultKind.LATENCY, "relay_pg", 2000,
                Map.of("latencyMs", -5, "stream", "upstream")));
        ActiveFault fractional = nemesis.apply(entry(12002, FaultKind.TIMEOUT, "relay_pg", 2000,
                Map.of("timeoutMs", 1.5, "stream", "both")));

        assertThat(List.of(badJitter, negative, fractional)).allSatisfy(f -> assertThat(f.applied()).isFalse());
        assertThat(topology.proxy(Link.RELAY_PG).toxics().getAll()).isEmpty();
        assertThat(nemesis.active()).isEmpty();
    }

    @Test
    @Order(13)
    void aBurstOnAnyOtherTopicIsRefused() {
        int calls = BURST_CALLS.size();
        int before = lines().size();

        ActiveFault burst = nemesis.apply(entry(13000, FaultKind.DUPLICATE_BURST, "no-such-topic", 0,
                Map.of("count", 10)));

        assertThat(burst.applied()).isFalse();
        assertThat(BURST_CALLS).hasSize(calls);
        assertThat(lines().subList(before, lines().size())).singleElement()
                .satisfies(l -> assertThat(l.get("error").asString()).contains("targets " + HarnessTopology.TOPIC));
    }

    private static List<JsonNode> lines() {
        JsonMapper json = JsonMapper.builder().build();
        try {
            return Files.readAllLines(dir.resolve("faults.jsonl")).stream().map(json::readTree).toList();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static FaultEntry entry(long atMs, FaultKind kind, String target, long durationMs,
                                    Map<String, Object> params) {
        return new FaultEntry(atMs, kind, target, durationMs, params);
    }

    private static long medianHealthMs() throws IOException, InterruptedException {
        List<Long> times = new ArrayList<>();
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (int i = 0; i < 5; i++) {
                long started = System.nanoTime();
                http.send(HttpRequest.newBuilder(URI.create(topology.apiUri() + "/actuator/health")).build(),
                        HttpResponse.BodyHandlers.discarding());
                times.add((System.nanoTime() - started) / 1_000_000);
            }
        }
        times.sort(Long::compare);
        return times.get(2);
    }

    /** Stands in for the replayer until it merges: records each call and reports everything produced. */
    private static final class RecordingBursts implements Bursts {
        @Override
        public int duplicate(long seed, int count) {
            BURST_CALLS.add(new long[] {0, seed, count});
            return count;
        }

        @Override
        public int reorder(long seed, int count) {
            BURST_CALLS.add(new long[] {1, seed, count});
            return count;
        }
    }
}
