package ledgerline.checker;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** I4: every transfer id the client saw acknowledged exists in the ledger. */
final class I4Durability implements Invariant {

    static final String ID = "I4-durability";
    private static final int BATCH = 1000;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public CheckResult check(CheckContext ctx) {
        if (ctx.history() == null) {
            return CheckResult.skipped(ID);
        }
        Set<String> acknowledged = new HashSet<>();
        HistoryKeys.of(ctx.history()).keys().values().forEach(k -> acknowledged.addAll(k.okTransferIds));
        return Db.read(ctx.ledger(), c -> check(c, acknowledged));
    }

    private CheckResult check(Connection c, Set<String> acknowledged) throws SQLException {
        Findings findings = new Findings(ID);
        List<String> ids = new ArrayList<>(acknowledged);
        for (int from = 0; from < ids.size(); from += BATCH) {
            List<String> batch = ids.subList(from, Math.min(ids.size(), from + BATCH));
            Set<String> found = existing(c, batch);
            batch.stream().filter(id -> !found.contains(id)).sorted()
                    .forEach(id -> findings.add("I4.missing-transfer", id));
        }
        return findings.build(acknowledged.size());
    }

    private static Set<String> existing(Connection c, List<String> batch) throws SQLException {
        Array ids = c.createArrayOf("text", batch.toArray());
        Set<String> found = new HashSet<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id::text FROM ledger.transfer WHERE id = ANY (?::uuid[])")) {
            ps.setArray(1, ids);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                }
            }
        } finally {
            ids.free();
        }
        return found;
    }
}
