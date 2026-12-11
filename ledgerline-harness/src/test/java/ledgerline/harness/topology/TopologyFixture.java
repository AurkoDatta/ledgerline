package ledgerline.harness.topology;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import ledgerline.checker.CheckContext;
import ledgerline.checker.CheckReport;
import ledgerline.checker.Checker;
import ledgerline.checker.Invariants;
import ledgerline.checker.RunInfo;
import ledgerline.client.ClientSettings;
import ledgerline.client.LedgerClient;
import ledgerline.client.Outcome;
import ledgerline.harness.support.AppImage;
import ledgerline.history.HistoryRecorder;
import ledgerline.workload.Workload;
import ledgerline.workload.WorkloadConfig;
import ledgerline.workload.WorkloadRunner;

/** Starts the topology from the app image and drives workloads and checks for the topology checks. */
public final class TopologyFixture {

    public final HarnessTopology topology;
    public final HistoryRecorder history = new HistoryRecorder();
    public final LedgerClient client;

    public TopologyFixture(Map<Target, Map<String, String>> appEnv) {
        topology = HarnessTopology.start(AppImage.IMAGE, AppImage.ROLES, appEnv);
        client = new LedgerClient(topology.apiUri(), HarnessTopology.API_KEY, history, System.nanoTime(),
                ClientSettings.DEFAULT);
    }

    public Workload workload(long seed, String prefix, int transfers) {
        return Workload.generate(new WorkloadConfig(seed, prefix, 50, transfers, 1_000_000, 50_000, "USD"));
    }

    public CompletableFuture<Map<Outcome, Long>> start(Workload workload, int concurrency) {
        WorkloadRunner.setup(client, workload);
        return CompletableFuture.supplyAsync(() -> WorkloadRunner.runTransfers(client, workload, concurrency));
    }

    public CheckReport check() {
        return Checker.run(new CheckContext(topology.checkerDataSource(), Optional.of(topology.checkerDataSource()),
                history.toHistory(), RunInfo.unnamed()), Invariants.ALL);
    }

    public long published() {
        return topology.count("SELECT count(*) FROM ledger.outbox WHERE published_at IS NOT NULL");
    }

    public long inbox() {
        return topology.count("SELECT count(*) FROM downstream.inbox");
    }

    public long activity() {
        return topology.count("SELECT count(*) FROM downstream.account_activity");
    }

    /** One measurement line, printed so a run's figures can be collected from the test output. */
    public static void result(String item, String format, Object... args) {
        System.out.println("RESULT|" + item + "|" + format.formatted(args));
    }

    public static void await(String what, Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            HarnessTopology.sleep(Duration.ofMillis(100));
        }
    }
}
