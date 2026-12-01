package ledgerline.history;

import java.util.Locale;

/** Event kinds in a history: an invocation, then exactly one completion kind. */
public enum EventType {
    INVOKE, OK, FAIL, INFO;

    public String json() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static EventType fromJson(String text) {
        for (EventType type : values()) {
            if (type.json().equals(text)) {
                return type;
            }
        }
        throw new IllegalArgumentException("unknown event type '" + text + "'");
    }
}
