package ledgerline.checker;

public enum Status {
    PASS, FAIL,
    /** A needed input is missing, so nothing was checked. Not a pass. */
    SKIPPED
}
