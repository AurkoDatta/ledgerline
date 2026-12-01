package ledgerline.checker;

import java.util.Optional;
import java.util.UUID;
import ledgerline.history.History;
import ledgerline.support.HistoryBuilder;
import ledgerline.support.ScratchLedger;
import org.junit.jupiter.api.BeforeEach;

/** Shared data: funding F (may overdraw), A and B (may not), two mints and two transfers. */
abstract class CheckerTestBase {

    UUID mintA;
    UUID mintB;
    UUID transfer1;
    UUID transfer2;

    @BeforeEach
    void cleanLedger() {
        ScratchLedger.reset();
        ScratchLedger.createAccount("F", true);
        ScratchLedger.createAccount("A", false);
        ScratchLedger.createAccount("B", false);
        mintA = ScratchLedger.post("m-A", "F", "A", 1000);
        mintB = ScratchLedger.post("m-B", "F", "B", 500);
        transfer1 = ScratchLedger.post("t-1", "A", "B", 300);
        transfer2 = ScratchLedger.post("t-2", "B", "A", 100);
    }

    /** The history a client would have recorded for the clean data. */
    HistoryBuilder cleanHistory() {
        return HistoryBuilder.history()
                .ok("mint", "m-A", "F", "A", 1000, mintA)
                .ok("mint", "m-B", "F", "B", 500, mintB)
                .ok("transfer", "t-1", "A", "B", 300, transfer1)
                .ok("transfer", "t-2", "B", "A", 100, transfer2);
    }

    CheckResult check(String invariantId, History history) {
        Invariant invariant = Invariants.STAGE1.stream()
                .filter(i -> i.id().equals(invariantId)).findFirst().orElseThrow();
        return invariant.check(new CheckContext(
                ScratchLedger.checkerDataSource(), Optional.empty(), history, RunInfo.unnamed()));
    }
}
