package ledgerline.harness.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;

import ledgerline.checker.CheckReport;
import ledgerline.checker.CheckResult;
import ledgerline.checker.Status;
import ledgerline.harness.run.HarnessOptions.Mutation;
import ledgerline.harness.run.RunOutcome.Outcome;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.schedule.ScheduleCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

class RunFilesTest {

    @TempDir
    Path dir;

    private static final RunSettings SETTINGS = new RunSettings(100, 16, 120_000, 0.01, 32, 14, 7.75);

    @Test
    void seedsAreDerivedWorkloadFirstThenScheduleFromTheRunSeed() {
        RunPlan plan = RunPlan.fresh(42, SETTINGS, Optional.empty(), EnumSet.allOf(FaultKind.class));

        SplittableRandom root = new SplittableRandom(42);
        assertThat(plan.workloadSeed()).isEqualTo(root.nextLong());
        assertThat(plan.scheduleSeed()).isEqualTo(root.nextLong());
        assertThat(plan.schedule()).isNotEmpty();
        assertThat(RunPlan.fresh(42, SETTINGS, Optional.empty(), EnumSet.allOf(FaultKind.class))).isEqualTo(plan);
    }

    @Test
    void aReplayReadsBackTheSameScheduleSeedsSettingsAndMutation() throws Exception {
        RunPlan original = RunPlan.fresh(-7, SETTINGS, Optional.of(Mutation.SKIP_IDEMPOTENCY),
                EnumSet.allOf(FaultKind.class));
        Path runJson = dir.resolve("run.json");
        RunJson.writeRunJson(runJson, original, context());

        RunPlan replayed = RunJson.readPlan(runJson);

        assertThat(replayed).isEqualTo(original);
        assertThat(ScheduleCodec.toJson(replayed.schedule())).isEqualTo(ScheduleCodec.toJson(original.schedule()));
    }

    @Test
    void runJsonHasEveryFieldWithSortedKeysAndNoAbsolutePaths() throws Exception {
        Path runJson = dir.resolve("run.json");
        RunJson.writeRunJson(runJson, RunPlan.fresh(1, SETTINGS, Optional.empty(), EnumSet.allOf(FaultKind.class)),
                context());

        JsonNode run = RunJson.JSON.readTree(Files.readString(runJson));
        assertThat(run.propertyNames()).containsExactly("activeSwitches", "args", "gitCommit", "gitDirty",
                "imageDigests", "mutation", "runId", "schedule", "scheduleSeed", "seed", "settings", "startedAt",
                "versions", "workloadSeed");
        assertThat(run.get("settings").propertyNames()).containsExactly("accounts", "apiPool", "concurrency",
                "dockerVm", "duplicateFraction", "durationMs");
        assertThat(run.get("mutation").isNull()).isTrue();
        assertThat(Files.readString(runJson)).doesNotContain(dir.toString()).endsWith("}\n");
    }

    @Test
    void outcomeRules() {
        CheckReport pass = report(0, false);
        CheckReport fail = report(3, false);
        CheckReport truncated = report(0, true);

        // of(setupFailed, crashed, nemesisError, drained, drainTimedOut, report)
        assertThat(RunOutcome.of(false, false, false, true, false, Optional.of(pass)))
                .isEqualTo(new RunOutcome(Outcome.PASS, null));
        assertThat(RunOutcome.of(false, false, false, true, false, Optional.of(fail)).outcome()).isEqualTo(Outcome.FAIL);
        assertThat(RunOutcome.of(true, false, false, false, false, Optional.empty())).isEqualTo(inconclusive("setup"));
        assertThat(RunOutcome.of(false, false, false, false, true, Optional.empty()))
                .isEqualTo(inconclusive("drain-timeout"));
        assertThat(RunOutcome.of(false, false, true, true, false, Optional.of(pass))).isEqualTo(inconclusive("nemesis"));
        assertThat(RunOutcome.of(false, false, false, true, false, Optional.of(truncated)))
                .isEqualTo(inconclusive("history-truncated"));
        // A crash after setup, before or after the drain succeeded.
        assertThat(RunOutcome.of(false, true, false, false, false, Optional.empty()))
                .isEqualTo(inconclusive("harness-error"));
        assertThat(RunOutcome.of(false, true, false, true, false, Optional.empty()))
                .isEqualTo(inconclusive("harness-error"));
        // The first cause wins: a drain timeout then a crash stays drain-timeout; setup beats a crash.
        assertThat(RunOutcome.of(false, true, false, false, true, Optional.empty()))
                .isEqualTo(inconclusive("drain-timeout"));
        assertThat(RunOutcome.of(true, true, false, false, false, Optional.empty())).isEqualTo(inconclusive("setup"));
        // An invariant skipped on a complete run is a harness defect, never a pass and never a FAIL.
        assertThat(RunOutcome.of(false, false, false, true, false, Optional.of(skipped())))
                .isEqualTo(inconclusive("harness-error"));
        // A broken invariant is a FAIL even when the nemesis failed, the history was cut short or the harness crashed.
        assertThat(RunOutcome.of(false, true, true, true, false, Optional.of(fail)).outcome()).isEqualTo(Outcome.FAIL);
        assertThat(RunOutcome.of(false, false, false, true, false, Optional.of(report(1, true))).outcome())
                .isEqualTo(Outcome.FAIL);
    }

    @Test
    void mutationIsDetectedOnlyThroughItsOwnSubCheck() {
        CheckReport duplicateEffect = reportWith("I6-effectively-once", "I6.effect-duplicate");
        CheckReport otherI6 = reportWith("I6-effectively-once", "I6.inbox-missing");
        CheckReport duplicateTransfers = reportWith("I3-idempotency", "I3.duplicate-transfers");

        assertThat(RunOutcome.mutationDetected(Optional.of(Mutation.SKIP_INBOX), Optional.of(duplicateEffect))).isTrue();
        assertThat(RunOutcome.mutationDetected(Optional.of(Mutation.SKIP_INBOX), Optional.of(otherI6))).isFalse();
        assertThat(RunOutcome.mutationDetected(Optional.of(Mutation.SKIP_IDEMPOTENCY), Optional.of(duplicateTransfers)))
                .isTrue();
        assertThat(RunOutcome.mutationDetected(Optional.of(Mutation.COMMIT_OFFSET_FIRST),
                Optional.of(reportWith("I6-effectively-once", "I6.effect-missing")))).isTrue();
        assertThat(RunOutcome.mutationDetected(Optional.of(Mutation.COMMIT_OFFSET_FIRST),
                Optional.of(reportWith("I6-effectively-once", "I6.inbox-missing")))).isTrue();
        assertThat(RunOutcome.mutationDetected(Optional.of(Mutation.COMMIT_OFFSET_FIRST), Optional.of(duplicateEffect)))
                .isFalse();
        assertThat(RunOutcome.mutationDetected(Optional.empty(), Optional.of(duplicateEffect))).isNull();
        assertThat(RunOutcome.mutationDetected(Optional.of(Mutation.SKIP_INBOX), Optional.empty())).isNull();
    }

    @Test
    void summaryCountsAppliedFaultsWithBurstsByTheirEndLine() throws Exception {
        Path faults = dir.resolve("faults.jsonl");
        Files.write(faults, List.of(
                line("start", "KILL", null), line("end", "KILL", null),
                line("start", "LATENCY", "IOException: refused"),
                line("start", "DUPLICATE_BURST", null), line("end", "DUPLICATE_BURST", "replayer down"),
                line("start", "REORDER_BURST", null), line("end", "REORDER_BURST", null)));

        Map<FaultKind, Long> applied = RunSummary.appliedFaults(faults);

        assertThat(applied).containsExactlyInAnyOrderEntriesOf(Map.of(FaultKind.KILL, 1L, FaultKind.REORDER_BURST, 1L));
        Map<String, Object> summary = RunSummary.build(new RunSummary.Inputs("r", 1, "abc1234", "2026-12-10T00:00:00Z",
                5, new RunOutcome(Outcome.PASS, null), Optional.empty(), Optional.empty(), Optional.empty(), applied,
                0, 0));
        assertThat(((Map<?, ?>) summary.get("faults")).keySet()).hasSize(8);
        assertThat(summary.keySet()).containsExactly("checkerMs", "durationMs", "failedInvariants", "faults",
                "gitCommit", "inconclusiveReason", "keys", "mutation", "mutationDetected", "ops", "outcome",
                "runId", "seed", "startedAt", "transfers", "violations");
    }

    @Test
    void errorTextShowsTheRepositoryAsDotAndTheHomeFolderAsTilde() {
        String home = System.getProperty("user.home");
        Path repo = Path.of(home, "work", "ledgerline");
        String text = "at " + repo.resolve("deploy/x.sql") + " and " + home + "/.m2/repository";

        assertThat(HarnessRun.withoutLocalPaths(text, repo)).isEqualTo("at ./deploy/x.sql and ~/.m2/repository");
    }

    private static CheckReport skipped() {
        return new CheckReport(List.of(new CheckResult("I6-effectively-once", Status.SKIPPED, 0, 0, List.of(),
                Map.of())), false);
    }

    private static String line(String phase, String kind, String error) {
        return "{\"error\":" + (error == null ? "null" : "\"" + error + "\"") + ",\"kind\":\"" + kind
                + "\",\"params\":{},\"phase\":\"" + phase + "\",\"t\":0,\"target\":\"x\"}";
    }

    private static RunOutcome inconclusive(String reason) {
        return new RunOutcome(Outcome.INCONCLUSIVE, reason);
    }

    private static CheckReport report(long violations, boolean truncated) {
        return new CheckReport(List.of(new CheckResult("I1-conservation", violations == 0 ? Status.PASS : Status.FAIL,
                10, violations, List.of(), Map.of())), truncated);
    }

    private static CheckReport reportWith(String invariant, String subCheck) {
        return new CheckReport(List.of(new CheckResult(invariant, Status.FAIL, 10, 2, List.of(),
                Map.of("violations." + subCheck, 2L))), false);
    }

    private static RunJson.Context context() {
        return new RunJson.Context("20261210T000000Z-1", "abc1234", false, Instant.parse("2026-12-10T00:00:00Z"),
                List.of("--seed", "1"), Map.of("postgres", "sha256:p", "kafka", "sha256:k", "toxiproxy", "sha256:t",
                "app", "sha256:a"), Map.of("java", "21"), List.of());
    }
}
