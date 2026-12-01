package ledgerline.settlement;

import java.time.Instant;
import java.util.UUID;

/**
 * One entry on the nostro account. {@code direction} is the nostro entry's own side (D or C), unchanged;
 * the settlement file repeats it as is. {@code amount} is in minor units.
 */
public record NostroMovement(UUID transferId, Instant postedAt, Direction direction, long amount, String currency) {

    public NostroMovement {
        if (transferId == null || postedAt == null || direction == null || currency == null) {
            throw new IllegalArgumentException("nostro movement fields must not be null");
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive: " + amount);
        }
    }
}
