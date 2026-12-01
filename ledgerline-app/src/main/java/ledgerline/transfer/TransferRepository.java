package ledgerline.transfer;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TransferRepository {

    private final JdbcClient jdbc;

    public TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Transfer insert(String key, TransferRequest r) {
        return jdbc.sql("""
                        INSERT INTO ledger.transfer
                            (idempotency_key, debit_account_id, credit_account_id, amount, currency, reference)
                        VALUES (:key, :debit, :credit, :amount, :currency, :reference)
                        RETURNING id, posted_at""")
                .param("key", key)
                .param("debit", r.debitAccountId())
                .param("credit", r.creditAccountId())
                .param("amount", r.amount())
                .param("currency", r.currency())
                .param("reference", r.reference())
                .query((rs, n) -> new Transfer(
                        rs.getObject("id", UUID.class), key, r.debitAccountId(), r.creditAccountId(),
                        r.amount(), r.currency(), r.reference(),
                        rs.getObject("posted_at", OffsetDateTime.class).toInstant()))
                .single();
    }

    public Optional<Transfer> find(UUID id) {
        return jdbc.sql("""
                        SELECT id, idempotency_key, debit_account_id, credit_account_id, amount, currency, reference,
                               posted_at
                        FROM ledger.transfer WHERE id = :id""")
                .param("id", id)
                .query((rs, n) -> new Transfer(
                        rs.getObject("id", UUID.class),
                        rs.getString("idempotency_key"),
                        rs.getString("debit_account_id"),
                        rs.getString("credit_account_id"),
                        rs.getLong("amount"),
                        rs.getString("currency"),
                        rs.getString("reference"),
                        rs.getObject("posted_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    public void insertEntry(UUID transferId, String accountId, Direction direction, long amount,
                            long accountSeq, long balanceAfter) {
        jdbc.sql("""
                        INSERT INTO ledger.entry (transfer_id, account_id, direction, amount, account_seq, balance_after)
                        VALUES (:transfer, :account, :direction, :amount, :seq, :balanceAfter)""")
                .param("transfer", transferId)
                .param("account", accountId)
                .param("direction", direction.code())
                .param("amount", amount)
                .param("seq", accountSeq)
                .param("balanceAfter", balanceAfter)
                .update();
    }

    /** Posting step 11. The payload's {@code eventId} is set from the same value as the row's {@code event_id}. */
    public void insertOutbox(UUID transferId, String eventType, String payload) {
        jdbc.sql("""
                        INSERT INTO ledger.outbox (event_id, transfer_id, event_type, payload)
                        SELECT g.e, :transfer, :type, CAST(:payload AS jsonb) || jsonb_build_object('eventId', g.e)
                        FROM (SELECT uuidv7() AS e) g""")
                .param("transfer", transferId)
                .param("type", eventType)
                .param("payload", payload)
                .update();
    }

    public enum Direction {
        DEBIT("D", -1),
        CREDIT("C", 1);

        private final String code;
        private final int sign;

        Direction(String code, int sign) {
            this.code = code;
            this.sign = sign;
        }

        public String code() {
            return code;
        }

        public long signed(long amount) {
            return sign * amount;
        }
    }
}
