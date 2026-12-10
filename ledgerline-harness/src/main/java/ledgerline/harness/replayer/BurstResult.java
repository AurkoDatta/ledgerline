package ledgerline.harness.replayer;

import java.util.List;
import java.util.UUID;

/**
 * What one burst did. {@code eventIds} holds the {@code event-id} header of each sampled record,
 * once each, in the order it was first re-produced.
 */
public record BurstResult(int sampled, int produced, List<UUID> eventIds) {

    public BurstResult {
        eventIds = List.copyOf(eventIds);
    }
}
