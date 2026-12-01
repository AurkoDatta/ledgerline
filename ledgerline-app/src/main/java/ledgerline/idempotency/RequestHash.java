package ledgerline.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import ledgerline.transfer.TransferRequest;

/**
 * SHA-256 of the canonical transfer request: the method and path, then each field in a fixed order,
 * joined with newlines. JSON field order and whitespace therefore never change the hash.
 */
public final class RequestHash {

    private static final String REQUEST_LINE = "POST /v1/transfers";

    private RequestHash() {
    }

    public static byte[] of(TransferRequest r) {
        String canonical = String.join("\n",
                REQUEST_LINE,
                r.debitAccountId(),
                r.creditAccountId(),
                Long.toString(r.amount()),
                r.currency(),
                r.reference() == null ? "" : r.reference());
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
