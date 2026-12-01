package ledgerline.transfer;

/** The result of one posting attempt. Every outcome is definite and already committed. */
public sealed interface PostingOutcome {

    record Posted(Transfer transfer, StoredResponse response) implements PostingOutcome {
    }

    record Rejected(RejectionCode code, StoredResponse response) implements PostingOutcome {
    }

    /** The key was used before with the same request; this is the stored response. */
    record Replayed(StoredResponse response) implements PostingOutcome {
    }

    /** The key was used before with a different request. Nothing was written. */
    record KeyReused() implements PostingOutcome {
    }
}
