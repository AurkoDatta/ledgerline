package ledgerline.workload;

import java.util.regex.Pattern;

/**
 * Inputs of a generated workload. The seed and the other fields fully determine the operations.
 *
 * @param keyPrefix prefix of every idempotency key, so runs against one database do not collide
 * @param accounts number of ordinary accounts, not counting the funding account
 * @param mintPerAccount amount minted from the funding account into each ordinary account
 * @param maxAmount largest transfer amount; amounts are drawn uniformly from 1 to this value
 * @param duplicateFraction share of the transfer keys, from 0 to 0.5, that a runner submits twice at once with
 *     the same body; the keys are chosen from the seed and do not change the transfers themselves
 */
public record WorkloadConfig(
        long seed, String keyPrefix, int accounts, int transfers, long mintPerAccount, long maxAmount, String currency,
        double duplicateFraction) {

    private static final double MAX_DUPLICATE_FRACTION = 0.5;

    /** A workload with no doubled submissions. */
    public WorkloadConfig(
            long seed, String keyPrefix, int accounts, int transfers, long mintPerAccount, long maxAmount,
            String currency) {
        this(seed, keyPrefix, accounts, transfers, mintPerAccount, maxAmount, currency, 0);
    }

    private static final Pattern PREFIX = Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final long MAX_AMOUNT = 1_000_000_000_000_000L;

    public WorkloadConfig {
        if (!PREFIX.matcher(keyPrefix).matches()) {
            throw new IllegalArgumentException("keyPrefix must match " + PREFIX.pattern());
        }
        if (!CURRENCY.matcher(currency).matches()) {
            throw new IllegalArgumentException("currency must be three upper-case letters");
        }
        if (accounts < 2) {
            throw new IllegalArgumentException("need at least two accounts to transfer between");
        }
        if (transfers < 0) {
            throw new IllegalArgumentException("transfers must not be negative");
        }
        if (!(duplicateFraction >= 0 && duplicateFraction <= MAX_DUPLICATE_FRACTION)) {
            throw new IllegalArgumentException(
                    "duplicateFraction must be between 0 and " + MAX_DUPLICATE_FRACTION + ": " + duplicateFraction);
        }
        if (mintPerAccount < 1 || maxAmount < 1 || mintPerAccount > MAX_AMOUNT || maxAmount > MAX_AMOUNT) {
            throw new IllegalArgumentException("amounts must be between 1 and " + MAX_AMOUNT);
        }
    }
}
