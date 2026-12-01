package ledgerline.recon;

import java.util.List;

/** Outcome of matching one file against the ledger. {@code breaks} are in report order. */
record ReconReport(int rowCount, int matched, List<ReconBreak> breaks, long driftAmount) {
}
