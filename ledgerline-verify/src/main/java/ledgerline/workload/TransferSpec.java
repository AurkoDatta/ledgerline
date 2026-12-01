package ledgerline.workload;

/** One transfer or mint request. {@code reference} is null when the request omits it. */
public record TransferSpec(
        String key, String debit, String credit, long amount, String currency, String reference) {}
