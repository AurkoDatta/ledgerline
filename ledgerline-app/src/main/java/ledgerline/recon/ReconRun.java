package ledgerline.recon;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A stored run with its breaks: the body of both the POST and the GET. */
record ReconRun(UUID runId, LocalDate valueDate, String fileSha256, int rowCount, int matched, long driftAmount,
                List<ReconBreak> breaks) {

    int breakCount() {
        return breaks.size();
    }
}
