package ledgerline.history;

import tools.jackson.databind.JsonNode;

/**
 * One line of a history. {@code t} is nanoseconds since run start. {@code code} and {@code http}
 * are set on completions that carry a server or client failure code; {@code value} is free-form.
 */
public record HistoryEvent(
        long t, int process, EventType type, String f, String key, JsonNode value, String code, Integer http) {

    public static HistoryEvent invoke(long t, int process, String f, String key, JsonNode value) {
        return new HistoryEvent(t, process, EventType.INVOKE, f, key, value, null, null);
    }

    public static HistoryEvent complete(
            long t, int process, EventType type, String f, String key, JsonNode value, String code, Integer http) {
        if (type == EventType.INVOKE) {
            throw new IllegalArgumentException("a completion cannot be an invoke");
        }
        return new HistoryEvent(t, process, type, f, key, value, code, http);
    }
}
