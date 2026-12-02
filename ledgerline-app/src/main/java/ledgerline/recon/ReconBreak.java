package ledgerline.recon;

import java.time.LocalDate;
import java.util.UUID;

/** A discrepancy. A side that does not exist has null amount, date and (for the bank) reference. */
record ReconBreak(BreakType type, UUID transferRef, String bankRef, Long ledgerAmount, Long bankAmount,
                  LocalDate ledgerDate, LocalDate bankDate) {

    /**
     * This break's share of the drift: the ledger amount for a missing or date-shifted row, the bank amount for a
     * row the ledger lacks, and the absolute difference for an amount mismatch.
     */
    long drift() {
        return switch (type) {
            case MISSING_IN_BANK, DATE_MISMATCH -> Math.abs(ledgerAmount);
            case MISSING_IN_LEDGER -> Math.abs(bankAmount);
            case AMOUNT_MISMATCH -> Math.abs(ledgerAmount - bankAmount);
        };
    }
}
