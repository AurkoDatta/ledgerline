package ledgerline.harness.topology;

import static ledgerline.harness.topology.TopologyFixture.await;
import static ledgerline.harness.topology.TopologyFixture.result;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import eu.rekawek.toxiproxy.model.ToxicDirection;
import ledgerline.checker.CheckReport;
import ledgerline.client.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.DockerClientFactory;

import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import org.testcontainers.containers.GenericContainer;

/**
 * The harness readiness checks, items 1 to 7, on one full topology. The tests run in order and share it;
 * every one ends with the system drained and every invariant holding, so the next starts clean.
 * Each measurement is printed as a RESULT line.
 */
@Tag("harness-checks")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TopologyChecksIT {

    private static final Duration DRAIN = Duration.ofSeconds(120);
    /** The consumer's whole log line for a commitSync that failed after the database commit. */
    private static final String COMMIT_FAILED =
            "Offset commit failed after the database commit; the records will be redelivered as no-ops";
    private static TopologyFixture fx;
    private static HarnessTopology topology;

    @BeforeAll
    static void startTopology() {
        long started = System.nanoTime();
        fx = new TopologyFixture(Map.of());
        topology = fx.topology;
        result("start", "whole topology ready in %d ms", (System.nanoTime() - started) / 1_000_000);
    }

    @AfterAll
    static void stopTopology() {
        if (topology != null) {
            topology.close();
        }
    }

    @Test
    @Order(1)
    void everyRoleIsReadyThroughItsOwnPath() {
        for (Target target : Target.values()) {
            topology.awaitReady(target);
        }
        // V3's tables exist, so the api ran every migration.
        assertThat(topology.count("SELECT count(*) FROM pg_class WHERE oid = to_regclass('ledger.recon_run')"))
                .isEqualTo(1);
    }

    @Test
    @Order(1)
    void everyPublishedPortIsOnLoopbackOnlyAlsoAfterARestart() {
        topology.kill(Target.API);
        topology.startAgain(Target.API);
        List<String> published = new ArrayList<>();
        for (Container container : DockerClientFactory.instance().client().listContainersCmd().exec()) {
            String name = container.getNames()[0];
            // Ryuk, which Testcontainers starts itself, carries the session id in its name instead of a label.
            if (!DockerClientFactory.SESSION_ID.equals(container.getLabels().get("org.testcontainers.sessionId"))
                    && !name.endsWith(DockerClientFactory.SESSION_ID)) {
                continue;
            }
            for (ContainerPort port : container.getPorts()) {
                if (port.getPublicPort() != null) {
                    published.add(name + " " + port.getIp());
                }
            }
        }

        assertThat(published).anyMatch(port -> port.startsWith("/testcontainers-ryuk-"))
                .allMatch(port -> port.endsWith(" 127.0.0.1"));
    }

    /** Item 7: drain reports done only when the system is really drained, and the checker then passes. */
    @Test
    @Order(2)
    void drainWaitsForRealQuiescenceAndTheCheckerPasses() throws Exception {
        topology.pause(Target.RELAY);
        try {
            Map<Outcome, Long> outcomes = fx.start(fx.workload(71L, "drain", 300), 16).get();
            assertThat(outcomes.getOrDefault(Outcome.APPLIED, 0L)).isPositive();
            assertThat(topology.unpublished()).isPositive();
            assertThat(topology.drain(() -> 0, Duration.ofSeconds(5))).as("drained while the relay is paused").isFalse();
        } finally {
            topology.unpause(Target.RELAY);
        }
        assertDrainedAndChecked("item7");
    }

    /** Item 1: each client uses its own listener and proxy, and a fault on one link leaves the other alone. */
    @Test
    @Order(3)
    void relayAndConsumerKafkaLinksAreIndependent() throws Exception {
        topology.proxy(Link.CONSUMER_KAFKA).disable();
        try {
            fx.start(fx.workload(72L, "link-c", 200), 8).get();
            await("relay publishes with the consumer link down", Duration.ofSeconds(60),
                    () -> topology.unpublished() == 0);
            long lag = topology.consumerLag();
            assertThat(lag).as("consumer lag with its link down").isPositive();
            result("item1", "consumer_kafka down: relay published everything, consumer lag %d", lag);

            topology.proxy(Link.RELAY_KAFKA).disable();
            topology.proxy(Link.CONSUMER_KAFKA).enable();
            await("consumer catches up with the relay link down", Duration.ofSeconds(60),
                    () -> topology.consumerLag() == 0);
            fx.start(fx.workload(73L, "link-r", 100), 8).get();
            HarnessTopology.sleep(Duration.ofSeconds(5));
            long unpublished = topology.unpublished();
            assertThat(unpublished).as("unpublished with the relay link down").isPositive();
            assertThat(topology.consumerLag()).isZero();
            result("item1", "relay_kafka down: consumer lag 0, %d events unpublished after 5 s", unpublished);
        } finally {
            topology.proxy(Link.RELAY_KAFKA).enable();
            topology.proxy(Link.CONSUMER_KAFKA).enable();
        }
        assertDrainedAndChecked("item1");
    }

    /** Item 6: latency toxics, each in one direction only. */
    @Test
    @Order(4)
    void latencyToxicsDelayOnlyTheirDirection() throws Exception {
        long baseline = medianHealthMs(5);
        var toxics = topology.proxy(Link.CLIENT_API).toxics();

        toxics.latency("lat_down", ToxicDirection.DOWNSTREAM, 300);
        long down = medianHealthMs(5);
        toxics.get("lat_down").remove();

        toxics.latency("lat_up", ToxicDirection.UPSTREAM, 300);
        long up = medianHealthMs(5);
        toxics.get("lat_up").remove();

        toxics.latency("lat_both_down", ToxicDirection.DOWNSTREAM, 300);
        toxics.latency("lat_both_up", ToxicDirection.UPSTREAM, 300);
        long both = medianHealthMs(5);
        toxics.get("lat_both_down").remove();
        toxics.get("lat_both_up").remove();
        long after = medianHealthMs(5);

        result("item6", "client_api median health call: baseline %d ms, 300 ms downstream %d ms, "
                + "300 ms upstream %d ms, both %d ms, after removal %d ms", baseline, down, up, both, after);
        assertThat(down).isBetween(300L, 600L);
        assertThat(up).isBetween(300L, 600L);
        assertThat(both).isBetween(600L, 900L);
        assertThat(after).isLessThan(100L);
    }

    /** Item 3: time from docker start to a real healthy call, per role, three times each. */
    @Test
    @Order(5)
    void restartTimesPerRole() {
        for (Target target : new Target[] {Target.POSTGRES, Target.API, Target.RELAY, Target.CONSUMER}) {
            List<Long> times = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                topology.kill(target);
                HarnessTopology.sleep(Duration.ofSeconds(1));
                long started = System.nanoTime();
                topology.startAgain(target);
                times.add((System.nanoTime() - started) / 1_000_000);
            }
            Collections.sort(times);
            result("item3", "%s restart to ready: %s ms (min %d, median %d, max %d)", target.alias(), times,
                    times.get(0), times.get(1), times.get(2));
        }
        // Postgres restarts leave the app pools to recover; make sure the system still works end to end.
        await("api answers again", Duration.ofSeconds(30), () -> {
            try {
                fx.start(fx.workload(74L, "after-restart", 20), 4).get();
                return true;
            } catch (Exception e) {
                return false;
            }
        });
        assertDrainedAndChecked("item3");
    }

    /**
     * Item 4: a container that comes back with a new IP. A filler container takes Postgres's address
     * while it is down; traffic through the proxies working afterwards shows Toxiproxy resolves its
     * upstream name per connection rather than caching the address.
     */
    @Test
    @Order(6)
    void toxiproxyFollowsAContainerToANewAddress() throws Exception {
        String before = topology.networkIp(Target.POSTGRES);
        topology.kill(Target.POSTGRES);
        try (GenericContainer<?> filler = new GenericContainer<>("postgres:18.7")
                .withNetwork(topology.network())
                .withCommand("sleep", "600")) {
            filler.start();
            topology.startAgain(Target.POSTGRES);
            String after = topology.networkIp(Target.POSTGRES);
            String fillerIp = filler.getContainerInfo().getNetworkSettings().getNetworks().values().iterator()
                    .next().getIpAddress();
            result("item4", "postgres IP before %s, after restart %s, filler took %s", before, after, fillerIp);
            assertThat(after).as("postgres came back on a new address").isNotEqualTo(before);

            Map<Outcome, Long> outcomes = fx.start(fx.workload(75L, "new-ip", 50), 4).get();
            assertThat(outcomes.getOrDefault(Outcome.APPLIED, 0L)).isPositive();
            result("item4", "after the address change: %s through api_pg, relay_pg and consumer_pg", outcomes);
            assertDrainedAndChecked("item4");
        }
    }

    /**
     * Item 2: the consumer group across a kill, pauses longer than session.timeout.ms (15 s) and one
     * longer than max.poll.interval.ms (60 s), all under load.
     */
    @Test
    @Order(7)
    void consumerGroupRecoversFromKillsAndLongPauses() throws Exception {
        CompletableFuture<Map<Outcome, Long>> running = fx.start(fx.workload(76L, "group", 6_000), 4);
        long seen = fx.inbox();
        await("consumer busy", Duration.ofSeconds(60), () -> fx.inbox() > seen + 200);

        topology.kill(Target.CONSUMER);
        topology.startAgain(Target.CONSUMER);
        result("item2", "consumer killed and restarted at inbox %d", fx.inbox());

        int pauses = 0;
        while (pauses < 4 && !topology.logs(Target.CONSUMER).contains(COMMIT_FAILED)) {
            pauseUnderLoad(Duration.ofSeconds(20));
            pauses++;
        }
        boolean commitFailed = topology.logs(Target.CONSUMER).contains(COMMIT_FAILED);
        result("item2", "after %d pause(s) of 20 s: CommitFailedException path taken: %s", pauses, commitFailed);

        pauseUnderLoad(Duration.ofSeconds(65));
        result("item2", "65 s pause (past max.poll.interval.ms) done at inbox %d", fx.inbox());

        running.get();
        assertDrainedAndChecked("item2");
        assertThat(fx.activity()).isEqualTo(2 * fx.published());
        assertThat(commitFailed).as("the offset-commit-failed path was taken in at least one pause").isTrue();
        // Counted since the consumer's last start, which was the kill above: the redeliveries after the
        // failed commits came back and were skipped by the inbox.
        double duplicates = topology.metric(Target.CONSUMER, "ledgerline_consumer_duplicates_skipped_total")
                .orElseThrow();
        result("item2", "duplicates skipped by the inbox since the kill: %.0f", duplicates);
        assertThat(duplicates).isPositive();
    }

    /** Item 5: memory of every container under load, and the Docker VM's total. */
    @Test
    @Order(8)
    void memoryUnderLoad() throws Exception {
        CompletableFuture<Map<Outcome, Long>> running = fx.start(fx.workload(77L, "memory", 6_000), 32);
        String peak = "";
        long peakTotal = 0;
        while (!running.isDone()) {
            DockerStats.Snapshot s = DockerStats.snapshot(topology);
            if (s.totalMiB() > peakTotal) {
                peakTotal = s.totalMiB();
                peak = s.toString();
            }
            HarnessTopology.sleep(Duration.ofSeconds(1));
        }
        running.get();
        result("item5", "peak sample: %s", peak);
        result("item5", "Docker VM memory %d MiB, CPUs %d", DockerStats.vmMemoryMiB(), DockerStats.vmCpus());
        assertDrainedAndChecked("item5");
    }

    private static void pauseUnderLoad(Duration pause) {
        topology.pause(Target.CONSUMER);
        try {
            HarnessTopology.sleep(pause);
        } finally {
            topology.unpause(Target.CONSUMER);
        }
        long seen = fx.inbox();
        await("consumer moving again", Duration.ofSeconds(90), () -> fx.inbox() > seen || topology.consumerLag() == 0);
    }

    private static void assertDrainedAndChecked(String item) {
        long started = System.nanoTime();
        assertThat(topology.drain(() -> 0, DRAIN)).as("drained within " + DRAIN).isTrue();
        long drainMs = (System.nanoTime() - started) / 1_000_000;
        CheckReport report = fx.check();
        assertThat(report.passed()).as(report.toJson()).isTrue();
        assertThat(fx.inbox()).isEqualTo(fx.published());
        result(item, "drained in %d ms; %d events, all invariants pass", drainMs, fx.published());
    }

    private static long medianHealthMs(int samples) throws IOException, InterruptedException {
        List<Long> times = new ArrayList<>();
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (int i = 0; i < samples; i++) {
                long started = System.nanoTime();
                HttpResponse<Void> response = http.send(
                        HttpRequest.newBuilder(URI.create(topology.apiUri() + "/actuator/health")).build(),
                        HttpResponse.BodyHandlers.discarding());
                times.add((System.nanoTime() - started) / 1_000_000);
                assertThat(response.statusCode()).isEqualTo(200);
            }
        }
        Collections.sort(times);
        return times.get(samples / 2);
    }
}
