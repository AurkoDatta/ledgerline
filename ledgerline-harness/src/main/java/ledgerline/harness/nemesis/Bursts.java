package ledgerline.harness.nemesis;

/**
 * Re-produces already published records into the topic. The harness wires the replayer here; the
 * nemesis needs only these two calls, so it does not depend on how records are sampled.
 */
public interface Bursts {

    /** Re-produces up to count sampled records, each twice in a row. Returns how many were produced. */
    int duplicate(long seed, int count);

    /** Re-produces up to count sampled records in a seeded shuffled order. Returns how many were produced. */
    int reorder(long seed, int count);
}
