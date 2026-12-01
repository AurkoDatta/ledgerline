package ledgerline.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import ledgerline.idempotency.IdempotencyKeys;
import ledgerline.idempotency.IdempotencyKeys.KeyOutcome;
import ledgerline.idempotency.RequestHash;
import ledgerline.transfer.PostingOutcome;
import ledgerline.transfer.PostingService;
import ledgerline.transfer.StoredResponse;
import ledgerline.transfer.TransferBodies;
import ledgerline.transfer.TransferRepository;
import ledgerline.transfer.TransferRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@Profile("api")
@RequestMapping("/v1/transfers")
class TransferController {

    static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final PostingService posting;
    private final TransferRepository transfers;
    private final IdempotencyKeys keys;
    private final TransferBodies bodies;
    private final JsonMapper json;

    TransferController(PostingService posting, TransferRepository transfers, IdempotencyKeys keys,
                       TransferBodies bodies, JsonMapper json) {
        this.posting = posting;
        this.transfers = transfers;
        this.keys = keys;
        this.bodies = bodies;
        this.json = json;
    }

    @PostMapping
    ResponseEntity<String> post(@RequestHeader(name = "Idempotency-Key", required = false) String key,
                                @RequestBody(required = false) TransferRequestBody body) {
        if (key == null || key.isEmpty()) {
            throw ApiProblem.badRequest("IDEMPOTENCY_KEY_MISSING", "The Idempotency-Key header is required");
        }
        RequestRules.idempotencyKey(key);
        TransferRequest request = RequestRules.transfer(body);
        PostingOutcome outcome = posting.post(key, RequestHash.of(request), request);
        return switch (outcome) {
            case PostingOutcome.Posted posted -> stored(posted.response(), false);
            case PostingOutcome.Rejected rejected -> stored(rejected.response(), false);
            case PostingOutcome.Replayed replayed -> stored(replayed.response(), true);
            case PostingOutcome.KeyReused reused -> throw ApiProblem.conflict("IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key " + key + " was used for a different request");
        };
    }

    @GetMapping("/{transferId}")
    ResponseEntity<String> get(@PathVariable String transferId) {
        return parseUuid(transferId)
                .flatMap(transfers::find)
                .map(t -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(bodies.posted(t)))
                .orElseThrow(() -> ApiProblem.notFound("TRANSFER_NOT_FOUND", "No transfer " + transferId));
    }

    /** Informational: a 404 here must not be read as "not applied" while the client's own request may still run. */
    @GetMapping(params = "idempotencyKey")
    ResponseEntity<String> getByKey(@RequestParam String idempotencyKey) {
        RequestRules.idempotencyKey(idempotencyKey);
        KeyOutcome outcome = keys.findOutcome(idempotencyKey)
                .orElseThrow(() -> ApiProblem.notFound("TRANSFER_NOT_FOUND",
                        "No outcome stored for Idempotency-Key " + idempotencyKey));
        String body = outcome.transferId() != null ? outcome.body() : rejection(idempotencyKey, outcome);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private String rejection(String key, KeyOutcome outcome) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotencyKey", key);
        body.put("status", "rejected");
        body.put("code", json.readTree(outcome.body()).path("code").asString());
        body.put("httpStatus", outcome.status());
        return json.writeValueAsString(body);
    }

    private static ResponseEntity<String> stored(StoredResponse response, boolean replayed) {
        MediaType type = response.status() < 300 ? MediaType.APPLICATION_JSON : MediaType.APPLICATION_PROBLEM_JSON;
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(response.status()).contentType(type);
        if (replayed) {
            builder.header(REPLAYED_HEADER, "true");
        }
        return builder.body(response.body());
    }

    private static Optional<UUID> parseUuid(String value) {
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
