package ledgerline.settlement;

/** The four discrepancy types the generator plants, named as the reconciliation engine reports them. */
public enum BreakType {
    MISSING_IN_BANK,
    MISSING_IN_LEDGER,
    AMOUNT_MISMATCH,
    DATE_MISMATCH
}
