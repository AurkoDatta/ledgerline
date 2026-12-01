package ledgerline.schema;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Writes ledger rows with plain SQL, so schema tests can build both correct and broken
 * transfers without the posting code.
 */
public final class LedgerFixture {

    private LedgerFixture() {
    }

    public static String uniqueId(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    public static void createAccount(Connection c, String id, String currency, boolean allowOverdraft) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ledger.account (id, currency, allow_overdraft) VALUES (?, ?, ?)")) {
            ps.setString(1, id);
            ps.setString(2, currency);
            ps.setBoolean(3, allowOverdraft);
            ps.executeUpdate();
        }
    }

    public static UUID insertTransfer(Connection c, String key, String debit, String credit, long amount, String currency)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ledger.transfer (idempotency_key, debit_account_id, credit_account_id, amount, currency)
                VALUES (?, ?, ?, ?, ?) RETURNING id""")) {
            ps.setString(1, key);
            ps.setString(2, debit);
            ps.setString(3, credit);
            ps.setLong(4, amount);
            ps.setString(5, currency);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    /** Moves the account balance and appends the matching entry, as posting step 9 does. */
    public static void insertEntry(Connection c, UUID transferId, String accountId, char direction, long amount)
            throws SQLException {
        long signed = direction == 'C' ? amount : -amount;
        long balance;
        long seq;
        try (PreparedStatement ps = c.prepareStatement("""
                UPDATE ledger.account SET balance = balance + ?, entry_seq = entry_seq + 1
                WHERE id = ? RETURNING balance, entry_seq""")) {
            ps.setLong(1, signed);
            ps.setString(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                balance = rs.getLong(1);
                seq = rs.getLong(2);
            }
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ledger.entry (transfer_id, account_id, direction, amount, account_seq, balance_after)
                VALUES (?, ?, ?, ?, ?, ?)""")) {
            ps.setObject(1, transferId);
            ps.setString(2, accountId);
            ps.setString(3, String.valueOf(direction));
            ps.setLong(4, amount);
            ps.setLong(5, seq);
            ps.setLong(6, balance);
            ps.executeUpdate();
        }
    }

    public static void insertIdempotencyKey(Connection c, String key, UUID transferId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body, transfer_id)
                VALUES (?, sha256(convert_to(?, 'UTF8')), 201, '{}'::jsonb, ?)""")) {
            ps.setString(1, key);
            ps.setString(2, key);
            ps.setObject(3, transferId);
            ps.executeUpdate();
        }
    }

    /** A complete, balanced transfer between two new accounts, committed. Returns the transfer id. */
    public static UUID postBalancedTransfer(Connection c, long amount) throws SQLException {
        c.setAutoCommit(false);
        UUID transferId = insertBalancedTransfer(c, amount);
        c.commit();
        return transferId;
    }

    /** The same rows as {@link #postBalancedTransfer} in the caller's open transaction, not committed. */
    public static UUID insertBalancedTransfer(Connection c, long amount) throws SQLException {
        String debit = uniqueId("funding");
        String credit = uniqueId("acct");
        String key = uniqueId("k");
        createAccount(c, debit, "USD", true);
        createAccount(c, credit, "USD", false);
        UUID transferId = insertTransfer(c, key, debit, credit, amount, "USD");
        insertEntry(c, transferId, debit, 'D', amount);
        insertEntry(c, transferId, credit, 'C', amount);
        insertIdempotencyKey(c, key, transferId);
        return transferId;
    }
}
