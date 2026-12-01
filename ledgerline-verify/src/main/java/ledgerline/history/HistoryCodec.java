package ledgerline.history;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Converts between {@link HistoryEvent} and one JSON line. */
final class HistoryCodec {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private HistoryCodec() {}

    static String toLine(HistoryEvent event) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("t", event.t());
        node.put("process", event.process());
        node.put("type", event.type().json());
        node.put("f", event.f());
        node.put("key", event.key());
        if (event.value() != null) {
            node.set("value", event.value());
        }
        if (event.code() != null) {
            node.put("code", event.code());
        }
        if (event.http() != null) {
            node.put("http", event.http());
        }
        return MAPPER.writeValueAsString(node);
    }

    static HistoryEvent fromLine(String line) {
        JsonNode node = MAPPER.readTree(line);
        JsonNode value = node.get("value");
        JsonNode code = node.get("code");
        JsonNode http = node.get("http");
        return new HistoryEvent(
                require(node, "t").asLong(),
                require(node, "process").asInt(),
                EventType.fromJson(require(node, "type").asString()),
                require(node, "f").asString(),
                require(node, "key").asString(),
                value == null || value.isNull() ? null : value,
                code == null || code.isNull() ? null : code.asString(),
                http == null || http.isNull() ? null : http.asInt());
    }

    private static JsonNode require(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            throw new IllegalArgumentException("missing field '" + field + "'");
        }
        return child;
    }
}
