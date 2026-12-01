package ledgerline.transfer;

/**
 * A posting attempt that ended without a definite stored outcome. The kind says what the client
 * may assume: the server knows whether it had sent COMMIT when the failure happened.
 */
public class PostingFailure extends RuntimeException {

    public enum Kind {
        /** Failed before COMMIT was sent; the transaction rolled back. Safe to retry. */
        NOT_APPLIED,
        /** Another request with the same key held the key lock past lock_timeout. */
        KEY_IN_FLIGHT,
        /** Failed during or after COMMIT; the transfer may or may not exist. */
        UNKNOWN
    }

    private final Kind kind;

    public PostingFailure(Kind kind, Throwable cause) {
        super("Posting failed: " + kind, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
