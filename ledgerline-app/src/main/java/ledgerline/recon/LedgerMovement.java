package ledgerline.recon;

import java.time.LocalDate;
import java.util.UUID;

/** One entry on the nostro account. {@code signedAmount} is positive for C and negative for D. */
record LedgerMovement(UUID transferId, LocalDate date, long signedAmount) {
}
