package ledgerline.consumer;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import ledgerline.relay.TransferPostedTopic;
import ledgerline.support.LedgerlineKafka;
import ledgerline.support.LedgerlinePostgres;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;

/** Produces events straight to the topic and reads the downstream tables, for the consumer tests. */
final class ConsumerTestSupport {

    static final Duration WAIT = Duration.ofSeconds(45);

    private ConsumerTestSupport() {
    }

    record Event(UUID eventId, UUID transferId, String debit, String credit, long amount) {

        static Event random(long amount) {
            String suffix = UUID.randomUUID().toString();
            return new Event(UUID.randomUUID(), UUID.randomUUID(), "d-" + suffix, "c-" + suffix, amount);
        }

        String payload() {
            return """
                    {"eventId":"%s","eventType":"TransferPosted","version":1,"transferId":"%s",\
                    "debitAccountId":"%s","creditAccountId":"%s","amount":%d,"currency":"USD",\
                    "reference":null,"postedAt":"%s"}""".formatted(eventId, transferId, debit, credit, amount,
                    Instant.parse("2026-12-01T10:00:00.123Z"));
        }
    }

    static void send(Event event) {
        send(event.transferId.toString(), event.eventId, event.payload().getBytes(StandardCharsets.UTF_8), null);
    }

    /** Sends one record and waits for the broker's acknowledgement. A null event id sends no header. */
    static void send(String key, UUID eventId, byte[] value, Integer partition) {
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, LedgerlineKafka.bootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class))) {
            ProducerRecord<String, byte[]> record = new ProducerRecord<>(TransferPostedTopic.NAME, partition, key, value);
            if (eventId != null) {
                record.headers()
                        .add(new RecordHeader("event-id", eventId.toString().getBytes(StandardCharsets.UTF_8)))
                        .add(new RecordHeader("event-type", "TransferPosted".getBytes(StandardCharsets.UTF_8)));
            }
            producer.send(record).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Could not produce a test record", e);
        }
    }

    /** One record to send in a batch: key, event-id header (null for none) and value. */
    record Outgoing(String key, UUID eventId, byte[] value) {
    }

    /**
     * Sends records to one partition from one producer with a linger, so they reach the broker in one
     * batch and the consumer polls them together.
     */
    static void sendTogether(int partition, Outgoing... records) {
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, LedgerlineKafka.bootstrapServers(),
                ProducerConfig.LINGER_MS_CONFIG, 200,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class))) {
            for (Outgoing out : records) {
                ProducerRecord<String, byte[]> record =
                        new ProducerRecord<>(TransferPostedTopic.NAME, partition, out.key(), out.value());
                if (out.eventId() != null) {
                    record.headers()
                            .add(new RecordHeader("event-id", out.eventId().toString().getBytes(StandardCharsets.UTF_8)))
                            .add(new RecordHeader("event-type", "TransferPosted".getBytes(StandardCharsets.UTF_8)));
                }
                producer.send(record);
            }
            producer.flush();
        } catch (Exception e) {
            throw new IllegalStateException("Could not produce the test records", e);
        }
    }

    static long count(String sql, Object param) {
        try (Connection c = LedgerlinePostgres.connect("ledgerline_checker");
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static long activityRows(UUID eventId) {
        return count("SELECT count(*) FROM downstream.account_activity WHERE event_id = ?", eventId);
    }

    static long inboxRows(UUID eventId) {
        return count("SELECT count(*) FROM downstream.inbox WHERE event_id = ? AND consumer = 'ledgerline-downstream'",
                eventId);
    }

    static long net(String account) {
        return count("SELECT coalesce(sum(net), 0) FROM downstream.account_totals WHERE account_id = ?", account);
    }

    static long eventCount(String account) {
        return count("SELECT coalesce(sum(event_count), 0) FROM downstream.account_totals WHERE account_id = ?", account);
    }

    static void awaitTrue(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            pause(Duration.ofMillis(100));
        }
    }

    static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    static void ensureTopic() {
        try {
            TransferPostedTopic.ensureExists(LedgerlineKafka.bootstrapServers());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
