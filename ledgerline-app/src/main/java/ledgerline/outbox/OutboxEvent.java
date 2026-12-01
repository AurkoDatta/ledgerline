package ledgerline.outbox;

import java.util.UUID;

/** One outbox row as the relay publishes it. {@code payload} is the event JSON exactly as stored. */
public record OutboxEvent(long id, UUID eventId, UUID transferId, String eventType, String payload) {
}
