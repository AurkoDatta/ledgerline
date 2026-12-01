package ledgerline.transfer;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** JSON bodies stored under an idempotency key: the posted transfer, or an RFC 9457 problem. */
@Component
public class TransferBodies {

    static final int UNPROCESSABLE = 422;

    private final JsonMapper json;

    public TransferBodies(JsonMapper json) {
        this.json = json;
    }

    public String posted(Transfer t) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("transferId", t.id().toString());
        body.put("idempotencyKey", t.idempotencyKey());
        body.put("debitAccountId", t.debitAccountId());
        body.put("creditAccountId", t.creditAccountId());
        body.put("amount", t.amount());
        body.put("currency", t.currency());
        body.put("reference", t.reference());
        body.put("status", "posted");
        body.put("postedAt", t.postedAt().toString());
        return json.writeValueAsString(body);
    }

    public String rejected(RejectionCode code) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "about:blank");
        body.put("title", "Unprocessable Content");
        body.put("status", UNPROCESSABLE);
        body.put("detail", code.detail());
        body.put("code", code.name());
        body.put("outcome", "not_applied");
        return json.writeValueAsString(body);
    }
}
