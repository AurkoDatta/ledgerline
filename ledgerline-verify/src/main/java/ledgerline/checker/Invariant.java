package ledgerline.checker;

/** One invariant from DESIGN.md 5.3. */
public interface Invariant {

    /** Stable id such as {@code I1-conservation}. */
    String id();

    CheckResult check(CheckContext ctx);
}
