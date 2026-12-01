package ledgerline.client;

import java.time.Duration;

/**
 * Client timing from DESIGN.md 3.4 and section 7: a 10 s request timeout, and an indefinite
 * request is retried up to 5 attempts within 30 s.
 */
public record ClientSettings(
        Duration requestTimeout, int maxAttempts, Duration retryWindow, Duration backoffBase, Duration backoffMax) {

    public static final ClientSettings DEFAULT = new ClientSettings(
            Duration.ofSeconds(10), 5, Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(2));

    public ClientSettings {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
    }

    Duration backoff(int attempt) {
        long factor = 1L << Math.min(attempt - 1, 20);
        Duration scaled = backoffBase.multipliedBy(factor);
        return scaled.compareTo(backoffMax) > 0 ? backoffMax : scaled;
    }
}
