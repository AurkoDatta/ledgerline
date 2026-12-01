package ledgerline.recon;

import java.time.LocalDate;
import java.util.UUID;

/** A discrepancy. A side that does not exist has null amount, date and (for the bank) reference. */
record ReconBreak(BreakType type, UUID transferRef, String bankRef, Long ledgerAmount, Long bankAmount,
                  LocalDate ledgerDate, LocalDate bankDate) {

    /** This break's share of the drift (DESIGN 13.1.4 rule 5). */
    long drift() {
        return switch (type) {
            case MISSING_IN_BANK, DATE_MISMATCH -> Math.abs(ledgerAmount);
            case MISSING_IN_LEDGER -> Math.abs(bankAmount);
            case AMOUNT_MISMATCH -> Math.abs(ledgerAmount - bankAmount);
        };
    }
}
