package ledgerline.consumer;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

import ledgerline.consumer.TransferPostedEvent.InvalidEventException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.header.Header;
import tools.jackson.databind.json.JsonMapper;

/**
 * Applies one polled batch inside the caller's transaction. Each event is recorded in the inbox and
 * its effect applied only when the inbox insert took a new row, so a redelivered event changes
 * nothing. A record that cannot be parsed goes to the dead-letter table and never blocks its partition.
 */
class BatchApplier {

    static final String GROUP_ID = "ledgerline-downstream";

    private final DownstreamRepository downstream;
    private final JsonMapper json;
    private final boolean skipInbox;

    BatchApplier(DownstreamRepository downstream, JsonMapper json, boolean skipInbox) {
        this.downstream = downstream;
        this.json = json;
        this.skipInbox = skipInbox;
    }

    /** Returns the number of records skipped as duplicates. */
    int apply(ConsumerRecords<String, byte[]> records) {
        int duplicates = 0;
        for (ConsumerRecord<String, byte[]> record : records) {
            if (!applyOne(record)) {
                duplicates++;
            }
        }
        return duplicates;
    }

    /** Returns false when the record was a duplicate and nothing was written for it. */
    boolean applyOne(ConsumerRecord<String, byte[]> record) {
        Optional<UUID> headerId = headerEventId(record);
        TransferPostedEvent event;
        try {
            event = TransferPostedEvent.parse(json, record.value() == null
                    ? null : new String(record.value(), StandardCharsets.UTF_8));
            if (headerId.isPresent() && !headerId.get().equals(event.eventId())) {
                throw new InvalidEventException("event-id header does not match payload eventId");
            }
        } catch (InvalidEventException e) {
            return deadLetter(record, e.getMessage());
        }
        if (!firstDelivery(event.eventId(), record)) {
            return false;
        }
        downstream.applyEffect(event);
        return true;
    }

    /**
     * Records a record that can never be applied, with its inbox row when it carries an event id, so
     * a redelivery of it is a duplicate rather than a second dead letter. Returns false for such a
     * duplicate.
     */
    boolean deadLetter(ConsumerRecord<String, byte[]> record, String reason) {
        Optional<UUID> eventId = headerEventId(record).or(() -> payloadEventId(record));
        if (eventId.isPresent() && !firstDelivery(eventId.get(), record)) {
            return false;
        }
        downstream.deadLetter(record.topic(), record.partition(), record.offset(), record.value(), reason);
        return true;
    }

    /** The inbox insert. Under the skip-inbox mutation every delivery counts as the first. */
    private boolean firstDelivery(UUID eventId, ConsumerRecord<String, byte[]> record) {
        if (skipInbox) {
            return true;
        }
        return downstream.insertInbox(GROUP_ID, eventId, record.topic(), record.partition(), record.offset());
    }

    /**
     * The eventId of a payload that parses, for a record the database refused that came without the
     * event-id header: its inbox row then makes a redelivery a duplicate rather than a second dead letter.
     */
    private Optional<UUID> payloadEventId(ConsumerRecord<String, byte[]> record) {
        try {
            return Optional.of(TransferPostedEvent.parse(json, record.value() == null
                    ? null : new String(record.value(), StandardCharsets.UTF_8)).eventId());
        } catch (InvalidEventException e) {
            return Optional.empty();
        }
    }

    private static Optional<UUID> headerEventId(ConsumerRecord<String, byte[]> record) {
        Header header = record.headers().lastHeader("event-id");
        if (header == null || header.value() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(new String(header.value(), StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
