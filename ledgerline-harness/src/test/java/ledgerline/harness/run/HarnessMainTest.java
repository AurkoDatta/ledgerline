package ledgerline.harness.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import ledgerline.harness.run.HarnessOptions.Mutation;
import ledgerline.harness.run.HarnessOptions.UsageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class HarnessMainTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void noArgumentsPrintsUsageAndSucceeds() {
        assertThat(run()).isEqualTo(HarnessMain.OK);
        assertThat(out()).isEqualTo(HarnessMain.USAGE).contains("--runs", "--seed", "--duration", "--replay",
                "--mutation");
        assertThat(err()).isEmpty();
    }

    @Test
    void helpPrintsUsage() {
        assertThat(run("--help")).isEqualTo(HarnessMain.OK);
        assertThat(out()).isEqualTo(HarnessMain.USAGE);
    }

    @Test
    void aBadArgumentIsAUsageErrorWithTheReasonAndTheUsage() {
        assertThat(run("--runs", "0")).isEqualTo(HarnessMain.USAGE_ERROR);
        assertThat(err()).startsWith("harness: --runs must be a whole number from 1 to 10000, got '0'")
                .contains(HarnessMain.USAGE);
        assertThat(out()).isEmpty();
    }

    @Test
    void validOptionsRunOneSeededPlanPerRunWithConsecutiveSeeds() {
        assertThat(run("--runs", "3", "--seed", "42", "--duration", "30s", "--mutation", "skip-inbox"))
                .isEqualTo(HarnessMain.OK);

        assertThat(runs.plans).extracting(RunPlan::seed).containsExactly(42L, 43L, 44L);
        assertThat(runs.plans).allSatisfy(p -> {
            assertThat(p.settings().durationMs()).isEqualTo(30_000);
            assertThat(p.mutation()).contains(Mutation.SKIP_INBOX);
            assertThat(p.schedule()).allSatisfy(e -> assertThat(e.atMs() + e.durationMs()).isLessThanOrEqualTo(30_000));
        });
        assertThat(runs.plans.get(0).workloadSeed()).isNotEqualTo(runs.plans.get(1).workloadSeed());
        assertThat(out()).startsWith("harness: run r-42 PASS " + runsDir.resolve("r-42") + "\n"
                + "harness: run r-43 PASS " + runsDir.resolve("r-43") + "\n"
                + "harness: run r-44 PASS " + runsDir.resolve("r-44") + "\n\n");
    }

    @Test
    void aCampaignEndsWithAResultsTableOfItsRunsAndTheirTotals() {
        runs.inconclusive.put(6L, "nemesis");

        assertThat(run("--runs", "3", "--seed", "5")).isEqualTo(HarnessMain.OK);

        assertThat(out()).contains("harness: run r-6 INCONCLUSIVE (nemesis: fault not applied) ");
        String table = out().substring(out().indexOf("\n\n") + 2);
        assertThat(table).isEqualTo("""
                seed                  outcome          transfers  violations  inconclusive reason
                5                     PASS                 1,005           0  -
                6                     INCONCLUSIVE         1,006           0  fault not applied
                7                     PASS                 1,007           0  -

                Runs (PASS / FAIL / INCONCLUSIVE): 2 / 0 / 1; inconclusive: fault not applied, seed 6
                Transfers across PASS runs: 2,012
                Invariant violations: 0
                """);
    }

    @Test
    void aMutationCampaignAddsTheMutationFigureInTheReadmeWords() {
        assertThat(run("--runs", "2", "--seed", "5", "--mutation", "skip-inbox")).isEqualTo(HarnessMain.OK);

        assertThat(out()).doesNotContain("Runs (PASS / FAIL / INCONCLUSIVE)", "Invariant violations")
                .endsWith("Mutation runs: violations detected in 2 of 2 runs that reached a verdict\n");
    }

    @Test
    void aSummaryThatCannotBeReadMakesTheCampaignARunError() {
        runs.writeSummaries = false;

        assertThat(run("--runs", "1", "--seed", "5")).isEqualTo(HarnessMain.RUN_ERROR);
        assertThat(err()).startsWith("harness: cannot print the results table: ").contains("summary.json");
    }

    @Test
    void aTableErrorWithoutAMessageIsNamedByItsClass() {
        runs.unreadableRunDirs = true;

        assertThat(run("--runs", "1", "--seed", "5")).isEqualTo(HarnessMain.RUN_ERROR);
        assertThat(err()).isEqualTo("harness: cannot print the results table: IllegalStateException\n");
    }

    @Test
    void aReplayRunsTheRecordedPlanOnce() {
        assertThat(run("--replay", "results/runs/x")).isEqualTo(HarnessMain.OK);

        assertThat(runs.plans).containsExactly(FakeRuns.RECORDED);
        assertThat(runs.replayedFrom).containsExactly(Path.of("results/runs/x"));
    }

    @Test
    void aReplayThatCannotBeReadIsAUsageErrorWithItsReason() {
        runs.replayFailure = new UncheckedIOException("cannot read results/runs/gone/run.json",
                new IOException("No such file"));

        assertThat(run("--replay", "results/runs/gone")).isEqualTo(HarnessMain.USAGE_ERROR);
        assertThat(err()).startsWith("harness: cannot replay results/runs/gone: cannot read results/runs/gone/run.json");
        assertThat(runs.plans).isEmpty();
    }

    @Test
    void aReplayErrorWithoutAMessageIsNamedByItsClass() {
        runs.replayFailure = new IllegalStateException();

        assertThat(run("--replay", "results/runs/gone")).isEqualTo(HarnessMain.USAGE_ERROR);
        assertThat(err()).isEqualTo("harness: cannot replay results/runs/gone: IllegalStateException\n");
    }

    @Test
    void aRunThatThrowsIsReportedAndTheCampaignGoesOn() {
        runs.failingSeed = 6;

        assertThat(run("--runs", "3", "--seed", "5")).isEqualTo(HarnessMain.RUN_ERROR);

        assertThat(runs.plans).extracting(RunPlan::seed).containsExactly(5L, 6L, 7L);
        assertThat(out()).contains("run r-5 PASS", "run r-7 PASS").doesNotContain("r-6")
                .contains("Runs (PASS / FAIL / INCONCLUSIVE): 2 / 0 / 0");
        assertThat(err()).contains("run with seed 6 stopped without a summary", "OutOfMemoryError: simulated");
    }

    @Test
    void helpAnywhereAndShortHelpPrintUsage() {
        assertThat(run("--runs", "5", "--help")).isEqualTo(HarnessMain.OK);
        assertThat(run("-h")).isEqualTo(HarnessMain.OK);
        assertThat(out()).isEqualTo(HarnessMain.USAGE + HarnessMain.USAGE);
        assertThat(runs.plans).isEmpty();
    }

    @Test
    void replayPathsAreRecordedRelativeToTheRepository() {
        Path repo = Path.of("/work/ledgerline");

        assertThat(HarnessMain.relativeArgs(List.of("--replay", "/work/ledgerline/results/runs/x"), repo))
                .containsExactly("--replay", "results/runs/x");
        assertThat(HarnessMain.relativeArgs(List.of("--replay", "results/runs/x"), repo))
                .containsExactly("--replay", "results/runs/x");
    }

    @Test
    void defaults() {
        HarnessOptions o = HarnessOptions.parse(List.of());

        assertThat(o.runs()).isEqualTo(1);
        assertThat(o.seed()).isEmpty();
        assertThat(o.duration()).isEqualTo(Duration.ofSeconds(120));
        assertThat(o.replay()).isEmpty();
        assertThat(o.mutation()).isEmpty();
    }

    @Test
    void parsesEveryRunOption() {
        HarnessOptions o = HarnessOptions.parse(List.of(
                "--mutation", "skip-idempotency", "--duration", "2m", "--seed", "-9223372036854775808", "--runs", "50"));

        assertThat(o.runs()).isEqualTo(50);
        assertThat(o.seed()).hasValue(Long.MIN_VALUE);
        assertThat(o.duration()).isEqualTo(Duration.ofMinutes(2));
        assertThat(o.mutation()).contains(Mutation.SKIP_IDEMPOTENCY);
        assertThat(o.isReplay()).isFalse();
    }

    @Test
    void parsesAReplay() {
        HarnessOptions o = HarnessOptions.parse(List.of("--replay", "results/runs/20261205T101500Z-42"));

        assertThat(o.isReplay()).isTrue();
        assertThat(o.replay()).contains(Path.of("results/runs/20261205T101500Z-42"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "--runs,abc                            | --runs must be a whole number",
            "--runs,10001                          | --runs must be a whole number",
            "--seed,1.5                            | --seed must be a 64-bit whole number",
            "--seed,9223372036854775808            | --seed must be a 64-bit whole number",
            "--duration,0s                         | --duration must be",
            "--duration,61m                        | --duration must be",
            "--duration,120                        | --duration must be",
            "--duration,1h                         | --duration must be",
            "--mutation,skip-everything            | --mutation must be one of [skip-idempotency, skip-inbox, commit-offset-first]",
            "--replay,                             | --replay needs a run directory",
            "--runs                                | --runs needs a value",
            "--runs,1,--runs,2                     | --runs given more than once",
            "--verbose,yes                         | unknown option '--verbose'",
            "--runs=5                              | unknown option '--runs=5'",
            "foo                                   | unknown option 'foo'",
            "--runs,+5                             | --runs must be a whole number",
            "--runs,007                            | --runs must be a whole number",
            "--replay,results/runs/x,--seed,1      | --replay takes everything from the recorded run",
            "--replay,results/runs/x,--mutation,skip-inbox | --replay takes everything from the recorded run"})
    void rejects(String args, String message) {
        List<String> list = List.of(args.split(",", -1));

        assertThatThrownBy(() -> HarnessOptions.parse(list))
                .isInstanceOf(UsageException.class)
                .hasMessageContaining(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1s", "120s", "60m", "3600s"})
    void acceptsDurationsFromOneSecondToOneHour(String value) {
        assertThat(HarnessOptions.parse(List.of("--duration", value)).duration())
                .isBetween(HarnessOptions.MIN_DURATION, HarnessOptions.MAX_DURATION);
    }

    private final FakeRuns runs = new FakeRuns();

    private int run(String... args) {
        return HarnessMain.run(List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), runs);
    }

    @TempDir
    Path runsDir;

    /** Records plans instead of starting containers, and writes the summary.json a run would. */
    private final class FakeRuns implements HarnessMain.Runs {
        static final RunPlan RECORDED = new RunPlan(7, 8, 9,
                new RunSettings(100, 16, 120_000, 0.01, 32, 14, 7.75), Optional.empty(), List.of());

        final List<RunPlan> plans = new ArrayList<>();
        final List<Path> replayedFrom = new ArrayList<>();
        RuntimeException replayFailure;
        long failingSeed = Long.MIN_VALUE;
        final Map<Long, String> inconclusive = new HashMap<>();
        boolean writeSummaries = true;
        boolean unreadableRunDirs;

        @Override
        public RunSettings settings(Duration window) {
            return new RunSettings(100, 16, window.toMillis(), 0.01, 32, 14, 7.75);
        }

        @Override
        public RunPlan replayPlan(Path runDir) {
            replayedFrom.add(runDir);
            if (replayFailure != null) {
                throw replayFailure;
            }
            return RECORDED;
        }

        @Override
        public HarnessRun.Result execute(RunPlan plan, List<String> args) {
            plans.add(plan);
            if (plan.seed() == failingSeed) {
                throw new OutOfMemoryError("simulated");
            }
            String reason = inconclusive.get(plan.seed());
            Path dir = runsDir.resolve("r-" + plan.seed());
            if (writeSummaries) {
                writeSummary(dir, plan, reason);
            }
            return new HarnessRun.Result("r-" + plan.seed(), unreadableRunDirs ? unreadable(dir) : dir, new RunOutcome(
                    reason == null ? RunOutcome.Outcome.PASS : RunOutcome.Outcome.INCONCLUSIVE, reason));
        }

        /** A path that can be printed but not read, and fails without a message. */
        private Path unreadable(Path dir) {
            return (Path) Proxy.newProxyInstance(Path.class.getClassLoader(), new Class<?>[] {Path.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("toString")) {
                            return dir.toString();
                        }
                        throw new IllegalStateException();
                    });
        }

        /** The fields the table reads; a mutation run is caught unless it is inconclusive. */
        private void writeSummary(Path dir, RunPlan plan, String reason) {
            boolean mutated = plan.mutation().isPresent();
            String json = """
                    {"seed": %d, "outcome": "%s", "inconclusiveReason": %s, "mutation": %s, "mutationDetected": %s,
                     "transfers": %d, "violations": %d,
                     "faults": {"KILL": 1, "PAUSE": 0, "LATENCY": 0, "TIMEOUT": 0, "RESET_PEER": 0, "DOWN": 0,
                                "DUPLICATE_BURST": 0, "REORDER_BURST": 0},
                     "ops": {"invoked": 1, "ok": 1, "fail": 0, "info": 0},
                     "keys": {"unsettled": 0, "applied": 0, "notApplied": 0}}
                    """.formatted(plan.seed(),
                    reason != null ? "INCONCLUSIVE" : mutated ? "FAIL" : "PASS",
                    reason == null ? "null" : "\"" + reason + "\"",
                    plan.mutation().map(m -> "\"" + m.flag() + "\"").orElse("null"),
                    !mutated || reason != null ? "null" : "true",
                    1000 + plan.seed(), mutated && reason == null ? 1 : 0);
            try {
                Files.createDirectories(dir);
                Files.writeString(dir.resolve("summary.json"), json);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
