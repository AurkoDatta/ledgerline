package ledgerline.settlement;

import java.time.Instant;
import java.util.UUID;

/**
 * One entry on the nostro account. {@code direction} is the nostro entry's own side (D or C), unchanged;
 * the settlement file repeats it as is. {@code amount} is in minor units.
 */
public record NostroMovement(UUID transferId, Instant postedAt, Direction direction, long amount, String currency) {

    /** The ledger's amount cap. */
    public static final long MAX_AMOUNT = 1_000_000_000_000_000L;

    public NostroMovement {
        if (transferId == null || postedAt == null || direction == null || currency == null) {
            throw new IllegalArgumentException("nostro movement fields must not be null");
        }
        if (amount <= 0 || amount > MAX_AMOUNT) {
            throw new IllegalArgumentException("amount must be 1 to " + MAX_AMOUNT + ": " + amount);
        }
    }
}
