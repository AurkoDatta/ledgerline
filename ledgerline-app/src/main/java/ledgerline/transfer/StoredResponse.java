package ledgerline.transfer;

/** An HTTP status and JSON body as stored under an idempotency key, byte for byte as it is replayed. */
public record StoredResponse(int status, String body) {
}
