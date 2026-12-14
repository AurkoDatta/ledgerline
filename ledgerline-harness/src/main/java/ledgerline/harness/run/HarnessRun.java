package ledgerline.harness.run;

import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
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
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Consumer;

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
    /** Generous: one restart can wait up to two minutes for a process to answer. */
    static final Duration END_GRACE = Duration.ofMinutes(3);
    private static final DateTimeFormatter RUN_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    /** Transfers generated per second of workload: above what the topology sustains, so it never runs dry. */
    private static final int TRANSFERS_PER_SECOND = 3_000;

    record Result(String runId, Path dir, RunOutcome outcome) {
    }

    /** Waits for the backlog to empty, as {@link HarnessTopology#drainUntilQuiet} does. */
    @FunctionalInterface
    interface Drain {
        boolean untilQuiet(HarnessTopology topology, LongSupplier clientInFlight, Consumer<String> progress);
    }

    private final Future<String> appImage;
    private final Path repoRoot;
    private final Path runsDir;
    private final PrintStream err;
    private final Function<CheckContext, CheckReport> checker;
    private final Drain drain;

    HarnessRun(Future<String> appImage, Path repoRoot, Path runsDir, PrintStream err) {
        this(appImage, repoRoot, runsDir, err, ctx -> Checker.run(ctx, Invariants.ALL));
    }

    /** {@code checker} runs the invariants on the drained run; tests replace it to make the check phase fail. */
    HarnessRun(Future<String> appImage, Path repoRoot, Path runsDir, PrintStream err,
               Function<CheckContext, CheckReport> checker) {
        this(appImage, repoRoot, runsDir, err, checker, HarnessTopology::drainUntilQuiet);
    }

    /** {@code drain} too is replaced by a test, to make the backlog unreadable. */
    HarnessRun(Future<String> appImage, Path repoRoot, Path runsDir, PrintStream err,
               Function<CheckContext, CheckReport> checker, Drain drain) {
        this.appImage = appImage;
        this.repoRoot = repoRoot;
        this.runsDir = runsDir;
        this.err = err;
        this.checker = checker;
        this.drain = drain;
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
        FaultLog faults = new FaultLog(dir.resolve("faults.jsonl"), () -> (System.nanoTime() - runStartNanos) / 1_000_000);
        try {
            try {
                topology = HarnessTopology.start(appImage, RunEnvironment.rolesSql(repoRoot), appEnv(plan.mutation()));
            } catch (RuntimeException | Error e) {
                phases.setupError = e;
            }
            writeRunJson(dir, plan, runId, gitCommit, startedAt, args, topology, phases);
            if (topology != null && phases.setupError == null) {
                try {
                    runPhases(plan, dir, topology, faults, runStartNanos, phases);
                } catch (RuntimeException | Error e) {
                    if (phases.workloadStarted) {
                        phases.crash = e;
                    } else {
                        phases.setupError = e;
                    }
                }
            }
        } finally {
            close(faults, phases);
            if (topology != null) {
                countTransfers(topology, phases);
                close(topology, phases);
            }
        }
        ensureHistoryFile(dir.resolve("history.jsonl.gz"), phases);

        RunOutcome outcome = RunOutcome.of(phases.setupError != null, phases.crash != null,
                faults.anyError() || !phases.healErrors.isEmpty() || !phases.endsFinished,
                phases.drained, phases.drainAttempted && !phases.drained, phases.report);
        reportErrors(runId, dir, phases, outcome);
        writeCheckJson(dir, phases);
        Map<String, Object> summary = RunSummary.build(new RunSummary.Inputs(runId, plan.seed(), gitCommit,
                startedAt.toString(), (System.nanoTime() - runStartNanos) / 1_000_000, outcome, plan.mutation(),
                phases.report, phases.history, RunSummary.appliedFaults(dir.resolve("faults.jsonl")),
                phases.transfers, phases.checkerMs));
        RunJson.write(dir.resolve("summary.json"), summary);
        return new Result(runId, dir, outcome);
    }

    /** run.json with everything the running topology can tell; without it if reading it fails. */
    private void writeRunJson(Path dir, RunPlan plan, String runId, String gitCommit, Instant startedAt,
                              List<String> args, HarnessTopology topology, Phases phases) {
        RunJson.Context context;
        try {
            context = context(runId, gitCommit, startedAt, args, topology, plan.mutation());
        } catch (RuntimeException e) {
            phases.notes.add("run.json written without image digests and switches: " + e);
            context = context(runId, gitCommit, startedAt, args, null, plan.mutation());
        }
        RunJson.writeRunJson(dir.resolve("run.json"), plan, context);
    }

    /** The row count after the run, even when a later phase crashed; it is the headline number. */
    private static void countTransfers(HarnessTopology topology, Phases phases) {
        try {
            phases.transfers = topology.count("SELECT count(*) FROM ledger.transfer");
        } catch (RuntimeException e) {
            phases.notes.add("could not count transfers: " + e);
        }
    }

    /** A run that never reached the workload still leaves an (empty) history file, so all five files exist. */
    private static void ensureHistoryFile(Path file, Phases phases) {
        if (Files.exists(file)) {
            return;
        }
        try {
            HistoryWriter.open(file).close();
        } catch (IOException e) {
            phases.notes.add("could not create an empty history file: " + e);
        }
    }

    /**
     * Whatever went wrong goes to stderr with its stack. A setup or harness-error run also gets
     * error.txt in its folder, with the repository root shown as "." and the home folder as "~", so a
     * committed result never carries an absolute path or a user name.
     */
    private void reportErrors(String runId, Path dir, Phases phases, RunOutcome outcome) {
        StringWriter text = new StringWriter();
        PrintWriter out = new PrintWriter(text);
        if (phases.setupError != null) {
            out.println("Setup failed:");
            phases.setupError.printStackTrace(out);
        }
        if (phases.crash != null) {
            out.println("The harness crashed after the workload started:");
            phases.crash.printStackTrace(out);
        }
        phases.healErrors.forEach(e -> out.println("Heal step failed: " + e));
        phases.notes.forEach(out::println);
        out.flush();
        if (text.getBuffer().isEmpty()) {
            return;
        }
        err.println("harness: run " + runId + " errors:");
        err.print(text);
        String reason = outcome.inconclusiveReason();
        if (!RunOutcome.SETUP.equals(reason) && !RunOutcome.HARNESS_ERROR.equals(reason)) {
            return;
        }
        try {
            Files.writeString(dir.resolve("error.txt"), withoutLocalPaths(text.toString(), repoRoot),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("harness: could not write error.txt: " + e);
        }
    }

    /** The repository root becomes "." and the home folder "~", longest first so the root wins. */
    static String withoutLocalPaths(String text, Path repoRoot) {
        String root = repoRoot.toAbsolutePath().normalize().toString();
        String home = System.getProperty("user.home");
        String out = text.replace(root, ".");
        return home == null || home.isBlank() ? out : out.replace(home, "~");
    }

    private static void close(AutoCloseable resource, Phases phases) {
        try {
            resource.close();
        } catch (Exception e) {
            phases.notes.add("could not close " + resource.getClass().getSimpleName() + ": " + e);
        }
    }

    /** What the phases leave behind for the outcome and the summary. */
    private static final class Phases {
        Throwable setupError;
        Throwable crash;
        final List<String> notes = new ArrayList<>();
        List<String> healErrors = List.of();
        boolean endsFinished = true;
        boolean drained;
        Optional<History> history = Optional.empty();
        Optional<CheckReport> report = Optional.empty();
        long transfers;
        long checkerMs;
        boolean workloadStarted;
        boolean drainAttempted;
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
            try {
                phases.drained = drain.untilQuiet(topology, client::inFlight,
                        line -> err.println("harness: run " + dir.getFileName() + " drain " + line));
                phases.drainAttempted = true;
            } catch (IllegalStateException e) {
                // The backlog could not be read, so this is harness-error; the history is still worth reading.
                phases.crash = e;
            }
            history.close();
            phases.history = Optional.of(HistoryReader.read(historyFile));
            if (phases.drained) {
                long started = System.nanoTime();
                phases.report = Optional.of(checker.apply(new CheckContext(topology.checkerDataSource(),
                        Optional.of(topology.checkerDataSource()), phases.history.get(),
                        new RunInfo(dir.getFileName().toString(), plan.seed()))));
                phases.checkerMs = (System.nanoTime() - started) / 1_000_000;
            }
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
