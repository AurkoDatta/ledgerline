package ledgerline.it.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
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
import ledgerline.workload.TransferSpec;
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
    /** The three kills fall after these fractions of the transfers: early, middle and late. */
    private static final double[] KILL_POINTS = {0.10, 0.50, 0.85};
    /** The fraction of the transfers posted just before each kill, while the app is frozen. */
    private static final double FROZEN_SLICE = 0.05;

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

    /** The outcomes of a run with three kills, and the progress and backlog the app had at each kill. */
    record KilledRun(Map<Outcome, Long> outcomes, List<Long> progress, List<Long> backlogs) {
    }

    /**
     * Creates and funds the accounts, then posts the transfers in parts and kills an app with SIGKILL
     * after each of {@link #KILL_POINTS}. Each part is posted while the app runs; once the app has made
     * progress since its last start and has work in hand, it is frozen with docker pause, the rest of
     * the part and the next slice of transfers are posted, and the frozen app gets the SIGKILL. So it
     * dies mid-stream with work outstanding however long its restarts take; the progress and backlog
     * are read while it is frozen. Then {@code kill} gets the frozen app: it sends the SIGKILL, starts
     * the app again and waits for a real health call. The next kill waits for progress the restarted
     * app made itself.
     */
    static KilledRun postAndKillAtThreePoints(String app, Workload workload, int concurrency,
                                              LongSupplier progress, LongSupplier backlog, Consumer<String> kill) {
        WorkloadRunner.setup(client, workload);
        int total = workload.transfers().size();
        List<Map<Outcome, Long>> parts = new ArrayList<>();
        List<Long> progressAtKills = new ArrayList<>();
        List<Long> backlogs = new ArrayList<>();
        long lastProgress = progress.getAsLong();
        int from = 0;
        for (double point : KILL_POINTS) {
            int start = from;
            int frozenFrom = (int) (total * (point - FROZEN_SLICE));
            int killAt = (int) (total * point);
            CompletableFuture<Map<Outcome, Long>> posting =
                    CompletableFuture.supplyAsync(() -> post(workload, start, frozenFrom, concurrency));
            awaitWorking(app, progress, backlog, lastProgress, posting);
            topology.pause(app);
            parts.add(posting.join());
            parts.add(post(workload, frozenFrom, killAt, concurrency));
            long outstanding = awaitBacklog(app, backlog);
            lastProgress = progress.getAsLong();
            progressAtKills.add(lastProgress);
            backlogs.add(outstanding);
            log.info("SIGKILL {} after transfer {} of {}: progress {}, {} outstanding",
                    app, killAt, total, lastProgress, outstanding);
            kill.accept(app);
            lastProgress = progress.getAsLong(); // the restarted app has to make progress of its own
            from = killAt;
        }
        parts.add(post(workload, from, total, concurrency));
        Map<Outcome, Long> outcomes = parts.stream()
                .flatMap(part -> part.entrySet().stream())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, Long::sum));
        return new KilledRun(outcomes, List.copyOf(progressAtKills), List.copyOf(backlogs));
    }

    /**
     * Waits until the app has made progress past {@code since} and has work in hand. Once the part has
     * been posted, progress alone is enough: the app is then working through what is left of it.
     */
    private static void awaitWorking(String app, LongSupplier progress, LongSupplier backlog, long since,
                                     CompletableFuture<?> posting) {
        long deadline = System.nanoTime() + DeliveryTopology.DRAIN_TIMEOUT.toNanos();
        while (true) {
            boolean busy = posting.isDone() || backlog.getAsLong() > 0;
            if (busy && progress.getAsLong() > since) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError(app + " made no progress past " + since);
            }
            DeliveryTopology.sleep(Duration.ofMillis(10));
        }
    }

    /** Posts transfers {@code from} (inclusive) to {@code to} (exclusive) of the workload and waits for every answer. */
    private static Map<Outcome, Long> post(Workload workload, int from, int to, int concurrency) {
        List<TransferSpec> slice = workload.transfers().subList(from, to);
        Set<String> keys = slice.stream().map(TransferSpec::key).collect(Collectors.toSet());
        Set<String> duplicates = workload.duplicateKeys().stream().filter(keys::contains).collect(Collectors.toSet());
        Workload part = new Workload(workload.fundingAccountId(), workload.accounts(), workload.mints(), slice, duplicates);
        return WorkloadRunner.runTransfers(client, part, concurrency);
    }

    /** Waits until the frozen app has work outstanding; for the consumer that needs the relay to publish first. */
    private static long awaitBacklog(String app, LongSupplier backlog) {
        long deadline = System.nanoTime() + DeliveryTopology.DRAIN_TIMEOUT.toNanos();
        while (true) {
            long outstanding = backlog.getAsLong();
            if (outstanding > 0) {
                return outstanding;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("no work outstanding for the frozen " + app);
            }
            DeliveryTopology.sleep(Duration.ofMillis(10));
        }
    }

    static CheckReport check() {
        DataSource checker = topology.checkerDataSource();
        return Checker.run(new CheckContext(checker, Optional.of(checker), history.toHistory(), RunInfo.unnamed()),
                Invariants.ALL);
    }
}
