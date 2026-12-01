package ledgerline.checker;

/** Identifies the run a check belongs to, for the report. */
public record RunInfo(String runId, long seed) {

    public static RunInfo unnamed() {
        return new RunInfo("unnamed", 0);
    }
}
