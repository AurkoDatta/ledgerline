package ledgerline.outbox;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxRepository {

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Locks the oldest unpublished rows for the current transaction. Selecting by
     * {@code published_at IS NULL}, never by a high-water mark on {@code id}: a transaction that took a
     * lower id can commit after one with a higher id, and a high-water mark would skip its row forever.
     */
    public List<OutboxEvent> lockUnpublished(int limit) {
        return jdbc.sql("""
                        SELECT id, event_id, transfer_id, event_type, payload::text AS payload
                        FROM ledger.outbox
                        WHERE published_at IS NULL
                        ORDER BY id
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED""")
                .param("limit", limit)
                .query((rs, n) -> new OutboxEvent(
                        rs.getLong("id"),
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("transfer_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("payload")))
                .list();
    }

    public int markPublished(List<Long> ids) {
        return jdbc.sql("UPDATE ledger.outbox SET published_at = now() WHERE id IN (:ids)")
                .param("ids", ids)
                .update();
    }

    /** Counted through the partial index on unpublished rows. */
    public long unpublishedCount() {
        return jdbc.sql("SELECT count(*) FROM ledger.outbox WHERE published_at IS NULL")
                .query(Long.class)
                .single();
    }
}
