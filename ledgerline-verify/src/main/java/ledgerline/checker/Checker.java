package ledgerline.checker;

import java.util.ArrayList;
import java.util.List;

/** Runs invariants against one context. */
public final class Checker {

    private Checker() {}

    /**
     * A failure to run an invariant (for example a missing grant) propagates instead of becoming a
     * result, so a broken checker can never look like a pass.
     */
    public static CheckReport run(CheckContext ctx, List<Invariant> invariants) {
        if (invariants.isEmpty()) {
            throw new IllegalArgumentException("no invariants to check: an empty set must not count as a pass");
        }
        List<CheckResult> results = new ArrayList<>();
        for (Invariant invariant : invariants) {
            try {
                results.add(invariant.check(ctx));
            } catch (RuntimeException e) {
                throw new IllegalStateException("invariant " + invariant.id() + " could not run: " + e.getMessage(), e);
            }
        }
        return new CheckReport(results, ctx.history() != null && ctx.history().truncated());
    }
}
