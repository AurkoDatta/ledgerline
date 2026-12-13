package ledgerline.harness.topology;

import java.time.Duration;

/**
 * Decides when a drain is over. Done when the client has nothing in flight, the outbox nothing
 * unpublished and the consumer no lag, all in the same poll. Progress means the sum of the three
 * reached a new low; a value that bounces up and down does not count. The drain gives up after
 * {@code stall} with no new low, or at {@code cap} whatever happens, so a timeout means stuck, not slow.
 * Giving up with no complete reading in the last {@code stall} is {@code UNREADABLE}: nothing is known
 * about the backlog then, so it cannot be called stuck.
 */
final class DrainWatch {

    enum State { DRAINED, DRAINING, STALLED, CAPPED, UNREADABLE }

    private final long stallNanos;
    private final long capNanos;
    private final long startedNanos;
    private long lowest = Long.MAX_VALUE;
    private long lastNewLowNanos;
    private long lastReadingNanos;

    DrainWatch(Duration stall, Duration cap, long startedNanos) {
        this.stallNanos = stall.toNanos();
        this.capNanos = cap.toNanos();
        this.startedNanos = startedNanos;
        this.lastNewLowNanos = startedNanos;
        this.lastReadingNanos = startedNanos;
    }

    /** One poll's readings. A reading that could not be taken is passed as null and is not progress. */
    State observe(Long inFlight, Long unpublished, Long lag, long nowNanos) {
        if (inFlight != null && unpublished != null && lag != null) {
            if (inFlight == 0 && unpublished == 0 && lag == 0) {
                return State.DRAINED;
            }
            lastReadingNanos = nowNanos;
            long sum = inFlight + unpublished + lag;
            if (sum < lowest) {
                lowest = sum;
                lastNewLowNanos = nowNanos;
            }
        }
        boolean capped = nowNanos - startedNanos >= capNanos;
        if (!capped && nowNanos - lastNewLowNanos < stallNanos) {
            return State.DRAINING;
        }
        if (nowNanos - lastReadingNanos >= stallNanos) {
            return State.UNREADABLE;
        }
        return capped ? State.CAPPED : State.STALLED;
    }
}
