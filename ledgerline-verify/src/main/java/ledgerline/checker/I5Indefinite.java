package ledgerline.checker;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/**
 * I5: every key the history could not settle resolves to exactly one state from the database, and
 * every key the server rejected has no transfer.
 */
final class I5Indefinite implements Invariant {

    static final String ID = "I5-indefinite";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public CheckResult check(CheckContext ctx) {
        if (ctx.history() == null) {
            return CheckResult.skipped(ID);
        }
        HistoryKeys history = HistoryKeys.of(ctx.history());
        return Db.read(ctx.ledger(), c -> check(c, history));
    }

    private CheckResult check(Connection c, HistoryKeys history) throws SQLException {
        Findings findings = new Findings(ID);
        Map<String, Integer> stored = TransferCounts.byKey(c);
        long unsettled = 0;
        long applied = 0;
        long notApplied = 0;
        for (HistoryKeys.KeyInfo info : history.keys().values()) {
            int transfers = stored.getOrDefault(info.key, 0);
            if (info.rejected && !info.ok) {
                if (transfers > 0) {
                    findings.add("I5.rejected-but-applied", info.key + " -> " + transfers + " transfers");
                }
            } else if (!info.settled()) {
                unsettled++;
                if (transfers > 1) {
                    findings.add("I5.multiple-transfers", info.key + " -> " + transfers + " transfers");
                } else if (transfers == 1) {
                    applied++;
                } else {
                    notApplied++;
                }
            }
        }
        findings.stat("unsettled", unsettled);
        findings.stat("applied", applied);
        findings.stat("not_applied", notApplied);
        return findings.build(history.keys().size());
    }
}
