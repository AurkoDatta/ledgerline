package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import javax.sql.DataSource;

import ledgerline.LedgerlineApplication;
import ledgerline.checker.CheckContext;
import ledgerline.checker.CheckReport;
import ledgerline.checker.Checker;
import ledgerline.checker.Invariants;
import ledgerline.checker.RunInfo;
import ledgerline.client.ClientSettings;
import ledgerline.client.LedgerClient;
import ledgerline.client.Outcome;
import ledgerline.history.HistoryRecorder;
import ledgerline.workload.Workload;
import ledgerline.workload.WorkloadConfig;
import ledgerline.workload.WorkloadRunner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * A fresh topology per test class, with the api role in this JVM. Each class runs one scenario,
 * because a mutation run leaves the downstream side deliberately wrong.
 */
abstract class DeliveryTestBase {

    static final int ACCOUNTS = 50;

    private static final Logger log = LoggerFactory.getLogger(DeliveryTestBase.class);

    static DeliveryTopology topology;
    static ConfigurableApplicationContext api;
    static HistoryRecorder history;
    static LedgerClient client;

    @BeforeAll
    static void startTopology() {
        topology = DeliveryTopology.start();
        Map<String, Object> properties = topology.apiProperties();
        api = new SpringApplicationBuilder(LedgerlineApplication.class)
                .profiles("api")
                .initializers(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("deliveryTest", properties)))
                .run();
        int port = Integer.parseInt(api.getEnvironment().getRequiredProperty("local.server.port"));
        history = new HistoryRecorder();
        client = new LedgerClient(URI.create("http://localhost:" + port), DeliveryTopology.API_KEY, history,
                System.nanoTime(), ClientSettings.DEFAULT);
    }

    @AfterAll
    static void stopTopology() {
        if (api != null) {
            api.close();
        }
        if (topology != null) {
            topology.close();
        }
    }

    static Workload workload(long seed, String prefix, int transfers) {
        return Workload.generate(new WorkloadConfig(seed, prefix, ACCOUNTS, transfers, 1_000_000, 50_000, "USD"));
    }

    /** Creates and funds the accounts, then posts the transfers on another thread. */
    static CompletableFuture<Map<Outcome, Long>> startWorkload(Workload workload, int concurrency) {
        WorkloadRunner.setup(client, workload);
        return CompletableFuture.supplyAsync(() -> WorkloadRunner.runTransfers(client, workload, concurrency));
    }

    /** Every transfer got a definite answer: no request left indefinite. */
    static void assertAllAnswered(Map<Outcome, Long> outcomes, int transfers) {
        long answered = outcomes.getOrDefault(Outcome.APPLIED, 0L) + outcomes.getOrDefault(Outcome.REJECTED, 0L);
        assertThat(answered).as("outcomes %s", outcomes).isEqualTo(transfers);
    }

    /**
     * Kills an app with SIGKILL at three points of a run (early, middle, late), chosen by a progress
     * count rather than by sleeps, each at a moment when it still has work outstanding. Restarts it
     * after each kill and waits for a real health call. Returns the backlog seen at each kill.
     */
    static List<Long> killAtThreePoints(String app, LongSupplier progress, LongSupplier backlog, long expectedTotal) {
        List<Long> backlogs = new ArrayList<>();
        for (double fraction : new double[] {0.10, 0.50, 0.85}) {
            long target = (long) (expectedTotal * fraction);
            long deadline = System.nanoTime() + DeliveryTopology.DRAIN_TIMEOUT.toNanos();
            while (true) {
                long outstanding = backlog.getAsLong();
                long done = progress.getAsLong();
                if (done >= target && outstanding > 0) {
                    backlogs.add(outstanding);
                    log.info("SIGKILL {} at progress {} (target {}), {} outstanding", app, done, target, outstanding);
                    break;
                }
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("never reached " + target + " with work outstanding for " + app);
                }
                DeliveryTopology.sleep(Duration.ofMillis(10));
            }
            topology.killAndRestart(app);
        }
        return backlogs;
    }

    static CheckReport check() {
        DataSource checker = topology.checkerDataSource();
        return Checker.run(new CheckContext(checker, Optional.of(checker), history.toHistory(), RunInfo.unnamed()),
                Invariants.ALL);
    }
}
