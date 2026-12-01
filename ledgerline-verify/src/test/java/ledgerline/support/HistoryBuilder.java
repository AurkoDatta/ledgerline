package ledgerline.support;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import ledgerline.history.EventType;
import ledgerline.history.History;
import ledgerline.history.HistoryEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Builds histories for tests: one process per operation, so every attempt pairs with its own invoke. */
public final class HistoryBuilder {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final List<HistoryEvent> events = new ArrayList<>();
    private int process;
    private long t;

    public static HistoryBuilder history() {
        return new HistoryBuilder();
    }

    private ObjectNode request(String debit, String credit, long amount) {
        return MAPPER.createObjectNode().put("debit", debit).put("credit", credit)
                .put("amount", amount).put("currency", "USD");
    }

    /** An attempt that got 201. */
    public HistoryBuilder ok(String f, String key, String debit, String credit, long amount, UUID transferId) {
        return ok(f, key, request(debit, credit, amount), transferId);
    }

    /** An attempt that got 201 for a request with the given currency and reference. */
    public HistoryBuilder ok(String f, String key, String debit, String credit, long amount, String currency,
            String reference, UUID transferId) {
        ObjectNode request = request(debit, credit, amount).put("currency", currency);
        if (reference != null) {
            request.put("reference", reference);
        }
        return ok(f, key, request, transferId);
    }

    private HistoryBuilder ok(String f, String key, JsonNode request, UUID transferId) {
        events.add(HistoryEvent.invoke(t++, ++process, f, key, request));
        events.add(HistoryEvent.complete(t++, process, EventType.OK, f, key,
                MAPPER.createObjectNode().put("transferId", transferId.toString()).put("replayed", false), null, 201));
        return this;
    }

    /** An attempt that got a 422. */
    public HistoryBuilder rejected(String f, String key, String debit, String credit, long amount) {
        events.add(HistoryEvent.invoke(t++, ++process, f, key, request(debit, credit, amount)));
        events.add(HistoryEvent.complete(t++, process, EventType.FAIL, f, key, null, "INSUFFICIENT_FUNDS", 422));
        return this;
    }

    /** An attempt that timed out. */
    public HistoryBuilder indefinite(String f, String key, String debit, String credit, long amount) {
        events.add(HistoryEvent.invoke(t++, ++process, f, key, request(debit, credit, amount)));
        events.add(HistoryEvent.complete(t++, process, EventType.INFO, f, key, null, "TIMEOUT", null));
        return this;
    }

    public History build() {
        return new History(events);
    }
}
