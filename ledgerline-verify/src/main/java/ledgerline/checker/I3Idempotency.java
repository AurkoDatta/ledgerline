package ledgerline.checker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.TreeSet;

/** I3: a key maps to at most one transfer, every transfer has its key row, every key was sent by the
 * client, and the history agrees. */
final class I3Idempotency implements Invariant {

    static final String ID = "I3-idempotency";

    private static final String DUPLICATES = """
            SELECT idempotency_key FROM ledger.transfer GROUP BY idempotency_key HAVING count(*) > 1
            """;

    private static final String MISSING_KEY_ROW = """
            SELECT t.id::text FROM ledger.transfer t
            WHERE NOT EXISTS (SELECT 1 FROM ledger.idempotency_key k WHERE k.transfer_id = t.id)
            """;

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
        Db.collect(c, DUPLICATES, findings, "I3.duplicate-transfers");
        Db.collect(c, MISSING_KEY_ROW, findings, "I3.missing-key-row");
        collectUnknownKeys(c, history, findings);
        for (Map.Entry<String, HistoryKeys.KeyInfo> entry : history.keys().entrySet()) {
            HistoryKeys.KeyInfo info = entry.getValue();
            if (info.okTransferIds.size() > 1) {
                findings.add("I3.history-mismatch", entry.getKey() + " -> " + new TreeSet<>(info.okTransferIds));
            } else if (info.ok && info.rejected) {
                findings.add("I3.history-mismatch", entry.getKey() + " -> both applied and rejected");
            }
        }
        long examined = Db.count(c, "SELECT count(*) FROM ledger.transfer");
        findings.stat("examined_keys", history.keys().size());
        return findings.build(examined);
    }

    /** A transfer under a key that no request in the history sent: money the client never asked for. */
    private static void collectUnknownKeys(Connection c, HistoryKeys history, Findings findings) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT idempotency_key FROM ledger.transfer")) {
            ps.setFetchSize(Db.FETCH);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String key = rs.getString(1);
                    if (!history.keys().containsKey(key)) {
                        findings.add("I3.unknown-key", key);
                    }
                }
            }
        }
    }
}
