package ledgerline.consumer;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Writes to the downstream schema. Every method runs inside the consumer's batch transaction. */
@Repository
class DownstreamRepository {

    private final JdbcClient jdbc;

    DownstreamRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns true when the event is new for this consumer, false when it was seen before. */
    boolean insertInbox(String consumer, UUID eventId, String topic, int partition, long offset) {
        return jdbc.sql("""
                        INSERT INTO downstream.inbox (consumer, event_id, topic, partition, kafka_offset)
                        VALUES (:consumer, :event, :topic, :partition, :offset)
                        ON CONFLICT DO NOTHING""")
                .param("consumer", consumer)
                .param("event", eventId)
                .param("topic", topic)
                .param("partition", partition)
                .param("offset", offset)
                .update() == 1;
    }

    /** Two activity rows and two running-total upserts, accounts in id order. */
    void applyEffect(TransferPostedEvent event) {
        OffsetDateTime postedAt = event.postedAt().atOffset(ZoneOffset.UTC);
        boolean debitFirst = event.debitAccountId().compareTo(event.creditAccountId()) < 0;
        String first = debitFirst ? event.debitAccountId() : event.creditAccountId();
        String second = debitFirst ? event.creditAccountId() : event.debitAccountId();
        for (String account : new String[] {first, second}) {
            long signed = account.equals(event.debitAccountId()) ? -event.amount() : event.amount();
            jdbc.sql("""
                            INSERT INTO downstream.account_activity (event_id, transfer_id, account_id, signed_amount, posted_at)
                            VALUES (:event, :transfer, :account, :signed, :postedAt)""")
                    .param("event", event.eventId())
                    .param("transfer", event.transferId())
                    .param("account", account)
                    .param("signed", signed)
                    .param("postedAt", postedAt)
                    .update();
            jdbc.sql("""
                            INSERT INTO downstream.account_totals AS t (account_id, net, event_count)
                            VALUES (:account, :signed, 1)
                            ON CONFLICT (account_id) DO UPDATE
                            SET net = t.net + EXCLUDED.net, event_count = t.event_count + 1""")
                    .param("account", account)
                    .param("signed", signed)
                    .update();
        }
    }

    void deadLetter(String topic, int partition, long offset, byte[] rawValue, String error) {
        jdbc.sql("""
                        INSERT INTO downstream.dead_letter (topic, partition, kafka_offset, raw_value, error)
                        VALUES (:topic, :partition, :offset, :raw, :error)""")
                .param("topic", topic)
                .param("partition", partition)
                .param("offset", offset)
                .param("raw", rawValue)
                .param("error", error)
                .update();
    }
}
