package ledgerline.harness.run;

import java.util.Optional;

import ledgerline.checker.CheckReport;
import ledgerline.checker.CheckResult;
import ledgerline.checker.Status;
import ledgerline.harness.run.HarnessOptions.Mutation;

/**
 * PASS, FAIL or INCONCLUSIVE, with the reason for INCONCLUSIVE. A violation is a FAIL even when the
 * run is otherwise inconclusive, because a broken invariant is real whatever else went wrong. A run
 * that never got far enough to check is INCONCLUSIVE.
 */
public record RunOutcome(Outcome outcome, String inconclusiveReason) {

    public enum Outcome { PASS, FAIL, INCONCLUSIVE }

    public static final String SETUP = "setup";
    public static final String NEMESIS = "nemesis";
    public static final String DRAIN_TIMEOUT = "drain-timeout";
    public static final String HISTORY_TRUNCATED = "history-truncated";
    /** The harness itself crashed after setup, or could not check an invariant on a complete run. */
    public static final String HARNESS_ERROR = "harness-error";

    /**
     * @param setupFailed  the topology or the account setup failed
     * @param crashed      the harness threw after setup, so later phases may not have run
     * @param nemesisError a fault failed to apply or to heal
     * @param drained      the drain reached quiescence in time; the checker does not run otherwise
     * @param drainTimedOut the drain ran and timed out: that cause came first, so a later crash keeps this reason
     * @param report       the checker's report, empty when the checker did not run
     */
    public static RunOutcome of(boolean setupFailed, boolean crashed, boolean nemesisError, boolean drained,
                                boolean drainTimedOut, Optional<CheckReport> report) {
        if (setupFailed) {
            return inconclusive(SETUP);
        }
        if (report.isPresent() && anyFailed(report.get())) {
            return new RunOutcome(Outcome.FAIL, null);
        }
        if (drainTimedOut) {
            return inconclusive(DRAIN_TIMEOUT);
        }
        if (crashed) {
            return inconclusive(HARNESS_ERROR);
        }
        if (!drained || report.isEmpty()) {
            return inconclusive(DRAIN_TIMEOUT);
        }
        if (nemesisError) {
            return inconclusive(NEMESIS);
        }
        if (report.get().historyTruncated()) {
            return inconclusive(HISTORY_TRUNCATED);
        }
        // Nothing failed and the history is whole, so anything short of a pass is an invariant that could
        // not be checked: on a harness run only a harness defect does that, and it must not count as a pass.
        return report.get().passed() ? new RunOutcome(Outcome.PASS, null) : inconclusive(HARNESS_ERROR);
    }

    private static boolean anyFailed(CheckReport report) {
        return report.results().stream().anyMatch(result -> result.status() == Status.FAIL);
    }

    /**
     * Null on a normal run. On a mutation run, true only when the sub-check that shows that mutation's
     * defect fired; false when the checker ran and it did not; null when the checker never ran.
     */
    public static Boolean mutationDetected(Optional<Mutation> mutation, Optional<CheckReport> report) {
        if (mutation.isEmpty() || report.isEmpty()) {
            return null;
        }
        CheckReport r = report.get();
        return switch (mutation.get()) {
            case SKIP_IDEMPOTENCY -> fired(r, "I3", "I3.duplicate-transfers") || fired(r, "I3", "I3.history-mismatch");
            case SKIP_INBOX -> fired(r, "I6", "I6.effect-duplicate");
            case COMMIT_OFFSET_FIRST -> fired(r, "I6", "I6.effect-missing") || fired(r, "I6", "I6.inbox-missing");
        };
    }

    private static boolean fired(CheckReport report, String invariantPrefix, String subCheck) {
        return report.results().stream()
                .filter(result -> result.invariantId().startsWith(invariantPrefix))
                .anyMatch(result -> result.hasViolation(subCheck));
    }

    private static RunOutcome inconclusive(String reason) {
        return new RunOutcome(Outcome.INCONCLUSIVE, reason);
    }

    /** Total violations across every invariant, for summary.json. */
    static long violations(CheckReport report) {
        return report.results().stream().mapToLong(CheckResult::violations).sum();
    }
}
