package ledgerline.consumer;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The fields of a TransferPosted version 1 event that the downstream effect needs. */
record TransferPostedEvent(UUID eventId, UUID transferId, String debitAccountId, String creditAccountId,
                           long amount, Instant postedAt) {

    static final String TYPE = "TransferPosted";
    static final int VERSION = 1;

    /** Parses and checks a record value. Throws {@link InvalidEventException} for anything malformed. */
    static TransferPostedEvent parse(JsonMapper json, String value) {
        if (value == null) {
            throw new InvalidEventException("record has no value");
        }
        JsonNode node;
        try {
            node = json.readTree(value);
        } catch (JacksonException e) {
            throw new InvalidEventException("value is not JSON: " + e.getOriginalMessage());
        }
        if (node == null || !node.isObject()) {
            throw new InvalidEventException("value is not a JSON object");
        }
        if (!TYPE.equals(text(node, "eventType"))) {
            throw new InvalidEventException("eventType is not " + TYPE);
        }
        JsonNode version = node.get("version");
        if (version == null || !version.isIntegralNumber() || version.asInt() != VERSION) {
            throw new InvalidEventException("version is not " + VERSION);
        }
        JsonNode amount = node.get("amount");
        if (amount == null || !amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() <= 0) {
            throw new InvalidEventException("amount is not a positive integer");
        }
        String debit = required(node, "debitAccountId");
        String credit = required(node, "creditAccountId");
        if (debit.equals(credit)) {
            throw new InvalidEventException("debit and credit account are the same");
        }
        return new TransferPostedEvent(uuid(node, "eventId"), uuid(node, "transferId"), debit, credit,
                amount.asLong(), instant(node, "postedAt"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.asString() : null;
    }

    private static String required(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null || value.isBlank()) {
            throw new InvalidEventException(field + " is missing");
        }
        return value;
    }

    private static UUID uuid(JsonNode node, String field) {
        try {
            return UUID.fromString(required(node, field));
        } catch (IllegalArgumentException e) {
            throw new InvalidEventException(field + " is not a UUID");
        }
    }

    private static Instant instant(JsonNode node, String field) {
        try {
            return Instant.parse(required(node, field));
        } catch (DateTimeParseException e) {
            throw new InvalidEventException(field + " is not an ISO instant");
        }
    }

    /** A record that can never be applied; it goes to the dead-letter table. */
    static final class InvalidEventException extends RuntimeException {
        InvalidEventException(String message) {
            super(message);
        }
    }
}
