package ledgerline.client;

/** How a request ended once the client stopped retrying. */
public enum Outcome {
    /** Some attempt got 2xx. */
    APPLIED,
    /** Some attempt got 422: the rejection is stored under the key, so nothing was applied. */
    REJECTED,
    /** Every attempt failed definitely and none was indefinite. */
    FAILED,
    /** No attempt settled the key and at least one was indefinite; only the database can say. */
    INDEFINITE
}
