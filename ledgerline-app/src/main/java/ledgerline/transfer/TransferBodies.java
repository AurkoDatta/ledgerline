package ledgerline.transfer;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

import ledgerline.problem.Problem;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** JSON bodies for transfers: the posted transfer, or the RFC 9457 problem for a business rejection. */
@Component
public class TransferBodies {

    static final int UNPROCESSABLE = 422;

    /** Timestamps go out in UTC with exactly millisecond precision. */
    public static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSX").withZone(ZoneOffset.UTC);

    private final JsonMapper json;

    public TransferBodies(JsonMapper json) {
        this.json = json;
    }

    /** The 201 body. {@code reference} is always present and is null when the request had none. */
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
        body.put("postedAt", timestamp(t.postedAt()));
        return json.writeValueAsString(body);
    }

    public String rejected(RejectionCode code) {
        return json.writeValueAsString(
                Problem.of(UNPROCESSABLE, "Unprocessable Content", code.name(), code.detail(), Problem.NOT_APPLIED));
    }

    public static String timestamp(Instant instant) {
        return TIMESTAMP.format(instant);
    }
}
