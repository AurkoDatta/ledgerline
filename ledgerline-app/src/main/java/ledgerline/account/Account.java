package ledgerline.account;

import java.time.Instant;

public record Account(
        String id,
        String currency,
        boolean allowOverdraft,
        long balance,
        long entrySeq,
        Instant createdAt) {
}
