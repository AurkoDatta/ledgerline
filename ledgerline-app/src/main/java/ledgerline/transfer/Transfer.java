package ledgerline.transfer;

import java.time.Instant;
import java.util.UUID;

public record Transfer(
        UUID id,
        String idempotencyKey,
        String debitAccountId,
        String creditAccountId,
        long amount,
        String currency,
        String reference,
        Instant postedAt) {
}
