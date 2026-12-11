package ledgerline.harness.run;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import ledgerline.checker.CheckContext;
import ledgerline.checker.CheckReport;
import ledgerline.checker.Checker;
import ledgerline.checker.Invariants;
import ledgerline.checker.RunInfo;
import ledgerline.client.ClientSettings;
import ledgerline.client.LedgerClient;
import ledgerline.client.Outcome;
import ledgerline.harness.nemesis.Bursts;
import ledgerline.harness.nemesis.FaultLog;
import ledgerline.harness.nemesis.Nemesis;
import ledgerline.harness.replayer.Replayer;
import ledgerline.harness.run.HarnessOptions.Mutation;
import ledgerline.harness.topology.HarnessTopology;
import ledgerline.harness.topology.Target;
import ledgerline.history.History;
import ledgerline.history.HistoryReader;
import ledgerline.history.HistoryWriter;
import ledgerline.workload.Workload;
import ledgerline.workload.WorkloadConfig;
import ledgerline.workload.WorkloadRunner;
import tools.jackson.databind.JsonNode;

/**
 * One harness run, phase by phase: start the topology, set up the accounts, warm up, run the
 * workload and the fault schedule together, heal, drain, check, write the five result files, tear
 * down. Whatever happens, the run ends with summary.json and an outcome; a crash in a phase becomes
 * INCONCLUSIVE with the matching reason rather than an exception.
 */
final class HarnessRun {

    static final Duration WARM_UP = Duration.ofSeconds(10);
    static final Duration HEAL_SETTLE = Duration.ofSeconds(5);
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(120);
    /** Generous: one restart can wait up to two minutes for a process to answer. */
    static final Duration END_GRACE = Duration.ofMinutes(3);
    private static final DateTimeFormatter RUN_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    /** Transfers generated per second of workload: above what the topology sustains, so it never runs dry. */
    private static final int TRANSFERS_PER_SECOND = 3_000;

    record Result(String runId, Path dir, RunOutcome outcome) {
    }

    private final Future<String> appImage;
    private final Path repoRoot;
    private final Path runsDir;

    HarnessRun(Future<String> appImage, Path repoRoot, Path runsDir) {
        this.appImage = appImage;
        this.repoRoot = repoRoot;
        this.runsDir = runsDir;
    }

    Result execute(RunPlan plan, List<String> args) {
        Instant startedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        long runStartNanos = System.nanoTime();
        String runId = RUN_ID_TIME.format(startedAt) + "-" + plan.seed();
        Path dir = runsDir.resolve(runId);
        createDirectories(dir);
        String gitCommit = RunEnvironment.gitCommit(repoRoot);

        Phases phases = new Phases();
        HarnessTopology topology = null;
        try (FaultLog faults = new FaultLog(dir.resolve("faults.jsonl"),
                () -> (System.nanoTime() - runStartNanos) / 1_000_000)) {
            try {
                topology = HarnessTopology.start(appImage, RunEnvironment.rolesSql(repoRoot), appEnv(plan.mutation()));
            } catch (RuntimeException e) {
                phases.setupError = e;
            }
            RunJson.writeRunJson(dir.resolve("run.json"), plan,
                    context(runId, gitCommit, startedAt, args, topology, plan.mutation()));
            if (topology != null) {
                try {
                    runPhases(plan, dir, topology, faults, runStartNanos, phases);
                } catch (RuntimeException e) {
                    // Before the workload starts this is a setup failure; after, the run never reached a
                    // drained state, which leaves the checker unrun and the outcome INCONCLUSIVE.
                    if (!phases.workloadStarted) {
                        phases.setupError = e;
                    }
                    phases.crash = e;
                }
            }
            RunOutcome outcome = RunOutcome.of(phases.setupError != null, faults.anyError() || !phases.healErrors.isEmpty()
                    || !phases.endsFinished, phases.drained, phases.report);
            writeCheckJson(dir, phases);
            Map<String, Object> summary = RunSummary.build(new RunSummary.Inputs(runId, plan.seed(), gitCommit,
                    startedAt.toString(), (System.nanoTime() - runStartNanos) / 1_000_000, outcome, plan.mutation(),
                    phases.report, phases.history, RunSummary.appliedFaults(dir.resolve("faults.jsonl")),
                    phases.transfers, phases.checkerMs));
            RunJson.write(dir.resolve("summary.json"), summary);
            return new Result(runId, dir, outcome);
        } finally {
            if (topology != null) {
                topology.close();
            }
        }
    }

    /** What the phases leave behind for the outcome and the summary. */
    private static final class Phases {
        RuntimeException setupError;
        List<String> healErrors = List.of();
        boolean endsFinished = true;
        boolean drained;
        Optional<History> history = Optional.empty();
        Optional<CheckReport> report = Optional.empty();
        long transfers;
        long checkerMs;
        boolean workloadStarted;
        RuntimeException crash;
    }

    private void runPhases(RunPlan plan, Path dir, HarnessTopology topology, FaultLog faults, long runStartNanos,
                           Phases phases) {
        Path historyFile = dir.resolve("history.jsonl.gz");
        LedgerClient client;
        try (HistoryWriter history = HistoryWriter.open(historyFile);
             Replayer replayer = new Replayer(topology.hostKafkaBootstrap(), HarnessTopology.TOPIC);
             FaultScheduler scheduler = new FaultScheduler(new Nemesis(topology, bursts(replayer), faults,
                     plan.scheduleSeed()))) {
            client = new LedgerClient(topology.apiUri(), HarnessTopology.API_KEY, history, runStartNanos,
                    ClientSettings.DEFAULT);
            RunSettings s = plan.settings();
            Duration window = Duration.ofMillis(s.durationMs());
            Workload workload = Workload.generate(new WorkloadConfig(plan.workloadSeed(), "run", s.accounts(),
                    transfersFor(WARM_UP.plus(window)), 1_000_000, 50_000, "USD", s.duplicateFraction()));
            try {
                WorkloadRunner.setup(client, workload);
            } catch (RuntimeException e) {
                phases.setupError = e;
                return;
            }

            phases.workloadStarted = true;
            CompletableFuture<Map<Outcome, Long>> running = CompletableFuture.supplyAsync(
                    () -> WorkloadRunner.runFor(client, workload, s.concurrency(), WARM_UP.plus(window)));
            Thread.sleep(WARM_UP);
            scheduler.start(plan.schedule());
            running.join();
            phases.endsFinished = scheduler.awaitAll(END_GRACE);

            // Every scheduled fault has ended by now; heal still sweeps everything in case one did not.
            Nemesis healer = new Nemesis(topology, bursts(replayer), faults, plan.scheduleSeed());
            phases.healErrors = healer.healAll(HEAL_SETTLE);
            phases.drained = topology.drain(client::inFlight, DRAIN_TIMEOUT);
            history.close();
            phases.history = Optional.of(HistoryReader.read(historyFile));
            if (phases.drained) {
                long started = System.nanoTime();
                phases.report = Optional.of(Checker.run(new CheckContext(topology.checkerDataSource(),
                        Optional.of(topology.checkerDataSource()), phases.history.get(),
                        new RunInfo(dir.getFileName().toString(), plan.seed())), Invariants.ALL));
                phases.checkerMs = (System.nanoTime() - started) / 1_000_000;
            }
            phases.transfers = topology.count("SELECT count(*) FROM ledger.transfer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write the run's history", e);
        }
    }

    /** The replayer behind the nemesis's burst calls. */
    private static Bursts bursts(Replayer replayer) {
        return new Bursts() {
            @Override
            public int duplicate(long seed, int count) {
                return replayer.duplicateBurst(seed, count).produced();
            }

            @Override
            public int reorder(long seed, int count) {
                return replayer.reorderBurst(seed, count).produced();
            }
        };
    }

    /** The mutation switch goes on the role it breaks, with the mutation profile next to the role's own. */
    static Map<Target, Map<String, String>> appEnv(Optional<Mutation> mutation) {
        Map<Target, Map<String, String>> env = new EnumMap<>(Target.class);
        mutation.ifPresent(m -> {
            Target role = m == Mutation.SKIP_IDEMPOTENCY ? Target.API : Target.CONSUMER;
            env.put(role, Map.of(
                    "SPRING_PROFILES_ACTIVE", role.alias() + ",mutation",
                    "LEDGERLINE_MUTATION_" + m.name(), "true"));
        });
        return env;
    }

    private RunJson.Context context(String runId, String gitCommit, Instant startedAt, List<String> args,
                                    HarnessTopology topology, Optional<Mutation> mutation) {
        Map<String, String> digests = new TreeMap<>();
        List<String> switches = List.of();
        if (topology != null) {
            digests.put("postgres", topology.imageId("postgres"));
            digests.put("kafka", topology.imageId("kafka"));
            digests.put("toxiproxy", topology.imageId("toxiproxy"));
            digests.put("app", topology.imageId(Target.API.alias()));
            switches = activeSwitches(topology, mutation);
        }
        Map<String, String> versions = new TreeMap<>(Map.of(
                "java", Runtime.version().toString(),
                "postgres", HarnessTopology.POSTGRES_IMAGE,
                "kafka", HarnessTopology.KAFKA_IMAGE,
                "toxiproxy", HarnessTopology.TOXIPROXY_IMAGE));
        return new RunJson.Context(runId, gitCommit, RunEnvironment.gitDirty(repoRoot), startedAt, args, digests,
                versions, switches);
    }

    /** The switches the mutated role reports at /actuator/info; on a normal run, the api's (none). */
    private static List<String> activeSwitches(HarnessTopology topology, Optional<Mutation> mutation) {
        Target role = mutation.map(m -> m == Mutation.SKIP_IDEMPOTENCY ? Target.API : Target.CONSUMER)
                .orElse(Target.API);
        List<String> switches = new ArrayList<>();
        for (JsonNode name : RunJson.JSON.readTree(topology.info(role)).path("mutations")) {
            switches.add(name.asString());
        }
        return switches;
    }

    private static void writeCheckJson(Path dir, Phases phases) {
        try {
            String json = phases.report.map(CheckReport::toJson)
                    .orElse("{\"checked\":false}");
            Files.writeString(dir.resolve("check.json"), json + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write check.json", e);
        }
    }

    static int transfersFor(Duration duration) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(10_000, duration.toSeconds() * TRANSFERS_PER_SECOND));
    }

    private static void createDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create " + dir, e);
        }
    }
}
