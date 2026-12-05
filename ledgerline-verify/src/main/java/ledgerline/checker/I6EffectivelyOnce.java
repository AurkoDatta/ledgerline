package ledgerline.checker;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import ledgerline.checker.I6Data.Account;
import ledgerline.checker.I6Data.Totals;

/**
 * I6: every transfer's event is published, delivered once and has its effect applied exactly once.
 *
 * <p>Checks within the ledger schema (event content against its transfer, unpublished events,
 * transfers without an event) run as SQL there. The ledger and downstream sides are never joined in
 * SQL, because downstream stands in for another service's database: their event ids are compared as
 * streams sorted by event id and merged, so memory stays flat however many events a run produced.
 * Only the per-account totals, one row per account, are held in memory.
 */
final class I6EffectivelyOnce implements Invariant {

    static final String ID = "I6-effectively-once";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public CheckResult check(CheckContext ctx) {
        if (ctx.downstream().isEmpty()) {
            return CheckResult.skipped(ID);
        }
        Findings findings = new Findings(ID);
        long transfers = Db.read(ctx.ledger(), ledger -> {
            I6Ledger.Counts counts = I6Ledger.check(ledger, findings);
            Map<String, Account> accounts = I6Ledger.accounts(ledger);
            Db.read(ctx.downstream().get(), downstream -> {
                I6EventMerge.Counts merged = I6EventMerge.compare(ledger, downstream, findings);
                checkTotals(accounts, I6Data.totals(downstream), findings);
                long deadLetters = I6Data.deadLetters(downstream, findings);
                findings.stat("outbox_events", counts.outboxEvents());
                findings.stat("unpublished", counts.unpublished());
                findings.stat("inbox_rows", merged.inboxRows());
                findings.stat("activity_rows", merged.activityRows());
                findings.stat("dead_letters", deadLetters);
                return null;
            });
            return counts.transfers();
        });
        return findings.build(transfers);
    }

    private static void checkTotals(Map<String, Account> accounts, Map<String, Totals> totals, Findings findings) {
        Set<String> ids = new HashSet<>(accounts.keySet());
        ids.addAll(totals.keySet());
        Account none = new Account(0, 0);
        Totals noTotals = new Totals(0, 0);
        for (String id : ids) {
            Account account = accounts.getOrDefault(id, none);
            Totals t = totals.getOrDefault(id, noTotals);
            if (t.net() != account.balance() || t.eventCount() != account.entrySeq()) {
                findings.add("I6.totals-mismatch", id);
            }
        }
    }
}
