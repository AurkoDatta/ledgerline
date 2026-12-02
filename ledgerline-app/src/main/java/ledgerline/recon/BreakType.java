package ledgerline.recon;

/** The four break types, in the order a report lists them. */
public enum BreakType {
    MISSING_IN_BANK,
    MISSING_IN_LEDGER,
    AMOUNT_MISMATCH,
    DATE_MISMATCH
}
