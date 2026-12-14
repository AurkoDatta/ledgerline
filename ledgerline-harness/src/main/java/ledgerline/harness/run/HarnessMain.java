package ledgerline.harness.run;

import java.io.PrintStream;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import ledgerline.harness.ErrorText;
import ledgerline.harness.report.RunTable;
import ledgerline.harness.run.HarnessOptions.UsageException;
import ledgerline.harness.schedule.FaultKind;

/** Command line entry point of the harness. */
public final class HarnessMain {

    static final int OK = 0;
    /** At least one run threw before it could write its summary; the others still ran. */
    static final int RUN_ERROR = 1;
    static final int USAGE_ERROR = 2;
    /** The image scripts/harness.sh builds from the repository's Dockerfile. */
    static final String APP_IMAGE = "ledgerline:harness";

    static final String USAGE = """
            Usage: harness [--runs K] [--seed S] [--duration D] [--mutation M]
                   harness --replay results/runs/<id>

              --runs K        number of seeded runs, 1 to %d (default 1)
              --seed S        64-bit seed of the first run; run i uses S + i
                              (default: picked at start and written to run.json)
              --duration D    fault window per run, seconds or minutes, 1s to 60m (default 120s)
              --mutation M    start the app with a mutation switch: skip-idempotency, skip-inbox or
                              commit-offset-first
              --replay DIR    rerun one recorded run from its run.json; takes no other option
              --help, -h      print this text

            Results go to results/runs/<utc-time>-<seed>/: run.json, faults.jsonl, history.jsonl.gz,
            check.json and summary.json.
            """.formatted(HarnessOptions.MAX_RUNS);

    private HarnessMain() {
    }

    /** What a campaign needs from the outside world; tests replace it. */
    interface Runs {
        RunSettings settings(Duration window);

        RunPlan replayPlan(Path runDir);

        HarnessRun.Result execute(RunPlan plan, List<String> args);
    }

    /**
     * Exits the JVM with the campaign's code. Under exec:java the plugin otherwise interrupts the
     * threads Testcontainers leaves behind and reports their InterruptedExceptions as a build failure.
     */
    public static void main(String[] args) {
        System.exit(run(List.of(args), System.out, System.err, new RealRuns()));
    }

    /** Parses the arguments, runs the campaign and returns the process exit code. */
    static int run(List<String> args, PrintStream out, PrintStream err, Runs runs) {
        if (args.isEmpty() || args.contains("--help") || args.contains("-h")) {
            out.print(USAGE);
            return OK;
        }
        HarnessOptions options;
        try {
            options = HarnessOptions.parse(args);
        } catch (UsageException e) {
            err.println("harness: " + ErrorText.message(e));
            err.print(USAGE);
            return USAGE_ERROR;
        }
        List<RunPlan> plans;
        try {
            plans = plans(options, runs);
        } catch (RuntimeException e) {
            String what = options.isReplay() ? "replay " + options.replay().orElseThrow() : "plan the runs";
            err.println("harness: cannot " + what + ": " + ErrorText.message(e));
            return USAGE_ERROR;
        }
        int code = OK;
        List<Path> finished = new ArrayList<>();
        for (RunPlan plan : plans) {
            try {
                HarnessRun.Result result = runs.execute(plan, args);
                RunOutcome o = result.outcome();
                out.println("harness: run " + result.runId() + " " + o.outcome()
                        + (o.inconclusiveReason() == null ? "" : " (" + RunTable.codeAndLabel(o.inconclusiveReason()) + ")")
                        + " " + result.dir());
                finished.add(result.dir());
            } catch (RuntimeException | Error e) {
                // One run that cannot even finish its summary must not stop the rest of the campaign.
                err.println("harness: run with seed " + plan.seed() + " stopped without a summary:");
                e.printStackTrace(err);
                code = RUN_ERROR;
            }
        }
        return printTable(finished, out, err) ? code : RUN_ERROR;
    }

    /** The results table of this invocation's runs, from their summary.json files. */
    private static boolean printTable(List<Path> runDirs, PrintStream out, PrintStream err) {
        if (runDirs.isEmpty()) {
            return true;
        }
        try {
            out.print("\n" + RunTable.render(runDirs));
            return true;
        } catch (RuntimeException e) {
            err.println("harness: cannot print the results table: " + ErrorText.message(e));
            return false;
        }
    }

    private static List<RunPlan> plans(HarnessOptions options, Runs runs) {
        if (options.isReplay()) {
            return List.of(runs.replayPlan(options.replay().orElseThrow()));
        }
        RunSettings settings = runs.settings(options.duration());
        long first = options.seed().isPresent() ? options.seed().getAsLong() : new SecureRandom().nextLong();
        List<RunPlan> plans = new ArrayList<>();
        for (int i = 0; i < options.runs(); i++) {
            plans.add(RunPlan.fresh(first + i, settings, options.mutation(), EnumSet.allOf(FaultKind.class)));
        }
        return plans;
    }

    /** run.json keeps paths relative to the repository root, so it holds nothing about this machine. */
    static List<String> relativeArgs(List<String> args, Path repoRoot) {
        List<String> out = new ArrayList<>(args);
        for (int i = 0; i + 1 < out.size(); i++) {
            if (out.get(i).equals("--replay")) {
                Path path = Path.of(out.get(i + 1));
                if (path.isAbsolute()) {
                    out.set(i + 1, repoRoot.toAbsolutePath().relativize(path).toString());
                }
            }
        }
        return out;
    }

    /** The real campaign: finds the repository and asks Docker only when a run is actually requested. */
    private static final class RealRuns implements Runs {
        private Path repoRoot;
        private HarnessRun harness;

        private synchronized HarnessRun harness() {
            if (harness == null) {
                repoRoot = RunEnvironment.repoRoot(Path.of(""));
                harness = new HarnessRun(CompletableFuture.completedFuture(APP_IMAGE), repoRoot,
                        repoRoot.resolve("results").resolve("runs"), System.err);
            }
            return harness;
        }

        @Override
        public RunSettings settings(Duration window) {
            return RunSettings.defaults(window.toMillis(), RunEnvironment.dockerCpus(),
                    RunEnvironment.dockerMemoryGiB());
        }

        @Override
        public RunPlan replayPlan(Path runDir) {
            harness();
            Path dir = runDir.isAbsolute() ? runDir : repoRoot.resolve(runDir);
            RunPlan recorded = RunJson.readPlan(dir.resolve("run.json"));
            // Everything that decides the run comes from run.json; the Docker VM is where it runs now.
            RunSettings here = recorded.settings().onDockerVm(RunEnvironment.dockerCpus(),
                    RunEnvironment.dockerMemoryGiB());
            return new RunPlan(recorded.seed(), recorded.workloadSeed(), recorded.scheduleSeed(), here,
                    recorded.mutation(), recorded.schedule());
        }

        @Override
        public HarnessRun.Result execute(RunPlan plan, List<String> args) {
            HarnessRun h = harness();
            return h.execute(plan, relativeArgs(args, repoRoot));
        }
    }

}
