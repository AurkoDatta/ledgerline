package ledgerline.checker;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** I4: every transfer id the client saw acknowledged exists in the ledger, holding what the client asked for. */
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
        Map<String, HistoryKeys.KeyInfo> acknowledged = new HashMap<>();
        for (HistoryKeys.KeyInfo info : HistoryKeys.of(ctx.history()).keys().values()) {
            info.okTransferIds.forEach(id -> acknowledged.put(id, info));
        }
        return Db.read(ctx.ledger(), c -> check(c, acknowledged));
    }

    private CheckResult check(Connection c, Map<String, HistoryKeys.KeyInfo> acknowledged) throws SQLException {
        Findings findings = new Findings(ID);
        List<String> ids = new ArrayList<>(acknowledged.keySet());
        for (int from = 0; from < ids.size(); from += BATCH) {
            List<String> batch = ids.subList(from, Math.min(ids.size(), from + BATCH));
            Map<String, Stored> found = existing(c, batch);
            for (String id : batch.stream().sorted().toList()) {
                Stored stored = found.get(id);
                if (stored == null) {
                    findings.add("I4.missing-transfer", id);
                } else if (!stored.matches(acknowledged.get(id))) {
                    findings.add("I4.content-mismatch", id + " stored " + stored + " for key " + stored.key());
                }
            }
        }
        return findings.build(acknowledged.size());
    }

    /** A transfer as stored. */
    private record Stored(String key, String debit, String credit, long amount, String currency, String reference) {

        /** True when the stored transfer is what the acknowledged request asked for. */
        boolean matches(HistoryKeys.KeyInfo info) {
            JsonNode request = info.request;
            return key.equals(info.key)
                    && request != null
                    && debit.equals(text(request, "debit"))
                    && credit.equals(text(request, "credit"))
                    && amount == info.amount()
                    && currency.equals(text(request, "currency"))
                    && java.util.Objects.equals(reference, text(request, "reference"));
        }

        private static String text(JsonNode node, String field) {
            return node.hasNonNull(field) ? node.get(field).asString() : null;
        }
    }

    private static Map<String, Stored> existing(Connection c, List<String> batch) throws SQLException {
        Array ids = c.createArrayOf("text", batch.toArray());
        Map<String, Stored> found = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id::text, idempotency_key, debit_account_id, credit_account_id, amount, currency, reference "
                        + "FROM ledger.transfer WHERE id = ANY (?::uuid[])")) {
            ps.setArray(1, ids);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.put(rs.getString(1), new Stored(rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getLong(5), rs.getString(6).trim(), rs.getString(7)));
                }
            }
        } finally {
            ids.free();
        }
        return found;
    }
}
