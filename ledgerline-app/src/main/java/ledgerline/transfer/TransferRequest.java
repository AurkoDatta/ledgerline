package ledgerline.transfer;

/** A transfer as the client asked for it. Field validation happens at the API boundary. */
public record TransferRequest(
        String debitAccountId,
        String creditAccountId,
        long amount,
        String currency,
        String reference) {
}
