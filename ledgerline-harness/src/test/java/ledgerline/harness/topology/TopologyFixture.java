package ledgerline.harness.topology;

import java.nio.file.Files;
import java.nio.file.Path;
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
import ledgerline.history.HistoryRecorder;
import ledgerline.workload.Workload;
import ledgerline.workload.WorkloadConfig;
import ledgerline.workload.WorkloadRunner;
import org.testcontainers.images.builder.ImageFromDockerfile;

/** Builds the app image from the copied jar and drives workloads and checks for the topology checks. */
final class TopologyFixture {

    static final Path ROLES = Path.of("..", "deploy", "postgres", "initdb", "01-roles.sql");
    private static final Path APP_JAR = Path.of("target", "app", "ledgerline.jar");

    /** Built once per JVM. */
    static final ImageFromDockerfile APP_IMAGE = new ImageFromDockerfile("ledgerline-harness-checks", false)
            .withFileFromPath("ledgerline.jar", requireJar())
            .withDockerfileFromBuilder(b -> b
                    .from("eclipse-temurin:21.0.13.1_2-jre-noble")
                    .copy("ledgerline.jar", "/app/ledgerline.jar")
                    .entryPoint("java", "-XX:MaxRAMPercentage=75", "-jar", "/app/ledgerline.jar")
                    .build());

    final HarnessTopology topology;
    final HistoryRecorder history = new HistoryRecorder();
    final LedgerClient client;

    TopologyFixture(Map<Target, Map<String, String>> appEnv) {
        topology = HarnessTopology.start(APP_IMAGE, ROLES, appEnv);
        client = new LedgerClient(topology.apiUri(), HarnessTopology.API_KEY, history, System.nanoTime(),
                ClientSettings.DEFAULT);
    }

    Workload workload(long seed, String prefix, int transfers) {
        return Workload.generate(new WorkloadConfig(seed, prefix, 50, transfers, 1_000_000, 50_000, "USD"));
    }

    CompletableFuture<Map<Outcome, Long>> start(Workload workload, int concurrency) {
        WorkloadRunner.setup(client, workload);
        return CompletableFuture.supplyAsync(() -> WorkloadRunner.runTransfers(client, workload, concurrency));
    }

    CheckReport check() {
        return Checker.run(new CheckContext(topology.checkerDataSource(), Optional.of(topology.checkerDataSource()),
                history.toHistory(), RunInfo.unnamed()), Invariants.ALL);
    }

    long published() {
        return topology.count("SELECT count(*) FROM ledger.outbox WHERE published_at IS NOT NULL");
    }

    long inbox() {
        return topology.count("SELECT count(*) FROM downstream.inbox");
    }

    long activity() {
        return topology.count("SELECT count(*) FROM downstream.account_activity");
    }

    /** One measurement line, printed so a run's figures can be collected from the test output. */
    static void result(String item, String format, Object... args) {
        System.out.println("RESULT|" + item + "|" + format.formatted(args));
    }

    static void await(String what, Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            HarnessTopology.sleep(Duration.ofMillis(100));
        }
    }

    private static Path requireJar() {
        if (!Files.isRegularFile(APP_JAR)) {
            throw new IllegalStateException(APP_JAR.toAbsolutePath()
                    + " is missing; run with -Pharness-checks so pre-integration-test copies the app jar");
        }
        return APP_JAR;
    }
}
