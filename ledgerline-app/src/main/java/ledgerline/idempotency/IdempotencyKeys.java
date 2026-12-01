package ledgerline.idempotency;

import java.util.Optional;
import java.util.UUID;

import ledgerline.transfer.StoredResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The idempotency key table. Uniqueness of a key lives here and nowhere else. All methods must run
 * inside the posting transaction.
 */
@Repository
public class IdempotencyKeys {

    private final JdbcClient jdbc;

    public IdempotencyKeys(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Serialises requests that share a key until the current transaction ends. */
    public void lock(String key) {
        jdbc.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked")
                .param("key", key)
                .query(Integer.class)
                .single();
    }

    public Optional<StoredKey> find(String key) {
        return jdbc.sql("""
                        SELECT request_hash, response_status, response_body::text AS body
                        FROM ledger.idempotency_key WHERE key = :key""")
                .param("key", key)
                .query((rs, n) -> new StoredKey(
                        rs.getBytes("request_hash"),
                        new StoredResponse(rs.getInt("response_status"), rs.getString("body"))))
                .optional();
    }

    /** Stores the outcome and returns it as the database will replay it. */
    public StoredResponse store(String key, byte[] requestHash, int status, String body, UUID transferId) {
        return jdbc.sql("""
                        INSERT INTO ledger.idempotency_key (key, request_hash, response_status, response_body, transfer_id)
                        VALUES (:key, :hash, :status, CAST(:body AS jsonb), :transfer)
                        RETURNING response_status, response_body::text AS body""")
                .param("key", key)
                .param("hash", requestHash)
                .param("status", status)
                .param("body", body)
                .param("transfer", transferId)
                .query((rs, n) -> new StoredResponse(rs.getInt("response_status"), rs.getString("body")))
                .single();
    }

    /** The stored outcome for a key, for the informational lookup by key. */
    public Optional<KeyOutcome> findOutcome(String key) {
        return jdbc.sql("""
                        SELECT response_status, transfer_id, response_body::text AS body
                        FROM ledger.idempotency_key WHERE key = :key""")
                .param("key", key)
                .query((rs, n) -> new KeyOutcome(
                        rs.getInt("response_status"),
                        rs.getObject("transfer_id", UUID.class),
                        rs.getString("body")))
                .optional();
    }

    public record KeyOutcome(int status, UUID transferId, String body) {
    }

    public record StoredKey(byte[] requestHash, StoredResponse response) {
    }
}
