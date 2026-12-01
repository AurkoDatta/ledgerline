package ledgerline.recon;

/** Break types in report order (DESIGN 4.4). */
public enum BreakType {
    MISSING_IN_BANK,
    MISSING_IN_LEDGER,
    AMOUNT_MISMATCH,
    DATE_MISMATCH
}
