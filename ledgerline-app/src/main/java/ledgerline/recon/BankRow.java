package ledgerline.recon;

import java.time.LocalDate;
import java.util.UUID;

/** One settlement file row. {@code signedAmount} is positive for C and negative for D. */
record BankRow(String bankRef, LocalDate valueDate, long signedAmount, UUID transferRef) {
}
