package ledgerline.checker;

/** One ledger invariant the checker verifies against the database and the history. */
public interface Invariant {

    /** Stable id such as {@code I1-conservation}. */
    String id();

    CheckResult check(CheckContext ctx);
}
