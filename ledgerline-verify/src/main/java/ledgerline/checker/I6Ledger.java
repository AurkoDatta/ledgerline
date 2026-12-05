package ledgerline.checker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

import ledgerline.checker.I6Data.Account;

/** The I6 checks that stay inside the ledger schema, where the outbox and the transfers live together. */
final class I6Ledger {

    /**
     * An event whose transfer is missing, or whose payload differs from it. A field that is absent and
     * one that is JSON null both read as NULL, so the comparisons use {@code IS NOT DISTINCT FROM}
     * where NULL is a valid value and {@code IS NOT TRUE} to count an unknown result as a mismatch.
     * The amount must be a JSON integer, not only equal in value.
     */
    private static final String CONTENT = """
            SELECT o.event_id::text FROM ledger.outbox o
            LEFT JOIN ledger.transfer t ON t.id = o.transfer_id
            WHERE t.id IS NULL
               OR (o.payload->>'eventId' = o.event_id::text
                   AND o.payload->>'transferId' = t.id::text
                   AND o.payload->>'debitAccountId' = t.debit_account_id
                   AND o.payload->>'creditAccountId' = t.credit_account_id
                   AND jsonb_typeof(o.payload->'amount') = 'number'
                   AND o.payload->>'amount' ~ '^-?[0-9]+$'
                   AND (o.payload->>'amount')::numeric = t.amount
                   AND o.payload->>'currency' = t.currency::text
                   AND o.payload->>'reference' IS NOT DISTINCT FROM t.reference) IS NOT TRUE
            ORDER BY o.id
            """;
    private static final String UNPUBLISHED =
            "SELECT event_id::text FROM ledger.outbox WHERE published_at IS NULL ORDER BY id";
    private static final String MISSING = """
            SELECT t.id::text FROM ledger.transfer t
            WHERE NOT EXISTS (SELECT 1 FROM ledger.outbox o WHERE o.transfer_id = t.id)
            ORDER BY t.id
            """;

    record Counts(long transfers, long outboxEvents, long unpublished) {}

    private I6Ledger() {}

    static Counts check(Connection ledger, Findings findings) throws SQLException {
        collect(ledger, CONTENT, findings, "I6.outbox-content");
        long unpublished = collect(ledger, UNPUBLISHED, findings, "I6.unpublished");
        collect(ledger, MISSING, findings, "I6.outbox-missing");
        return new Counts(Db.count(ledger, "SELECT count(*) FROM ledger.transfer"),
                Db.count(ledger, "SELECT count(*) FROM ledger.outbox"), unpublished);
    }

    /** One row per account; small whatever the run's size. */
    static Map<String, Account> accounts(Connection ledger) throws SQLException {
        Map<String, Account> accounts = new HashMap<>();
        try (PreparedStatement ps = ledger.prepareStatement("SELECT id, balance, entry_seq FROM ledger.account");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                accounts.put(rs.getString(1), new Account(rs.getLong(2), rs.getLong(3)));
            }
        }
        return accounts;
    }

    private static long collect(Connection c, String sql, Findings findings, String subCheck) throws SQLException {
        long count = 0;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setFetchSize(Db.FETCH);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    count++;
                    findings.add(subCheck, rs.getString(1));
                }
            }
        }
        return count;
    }
}
