package ledgerline.client;

import java.time.Duration;
import ledgerline.history.EventType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The classified result of one HTTP attempt, as recorded in the history. */
record Attempt(EventType type, Integer http, String code, JsonNode body, boolean replayed, Duration retryAfter) {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static Attempt indefinite(String code, Integer http) {
        return new Attempt(EventType.INFO, http, code, null, false, null);
    }

    static Attempt fromResponse(int status, String text, boolean replayed, Duration retryAfter) {
        JsonNode body = parse(text);
        String code = body != null && body.hasNonNull("code") ? body.get("code").asString() : null;
        if (status >= 200 && status < 300) {
            return new Attempt(EventType.OK, status, null, body, replayed, null);
        }
        if (status >= 400 && status < 500) {
            return new Attempt(EventType.FAIL, status, code, body, false, retryAfter);
        }
        if (status == 503 && body != null && "not_applied".equals(textOf(body, "outcome"))) {
            return new Attempt(EventType.FAIL, status, code, body, false, retryAfter);
        }
        return new Attempt(EventType.INFO, status, code == null ? "HTTP_" + status : code, body, false, retryAfter);
    }

    /** Value of the completion event: transfer id and replay flag for a success, nothing otherwise. */
    JsonNode historyValue() {
        if (type != EventType.OK) {
            return null;
        }
        ObjectNode value = MAPPER.createObjectNode();
        if (body != null && body.hasNonNull("transferId")) {
            value.put("transferId", body.get("transferId").asString());
        }
        value.put("replayed", replayed);
        return value;
    }

    private static String textOf(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asString() : null;
    }

    private static JsonNode parse(String text) {
        try {
            return text == null || text.isBlank() ? null : MAPPER.readTree(text);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
