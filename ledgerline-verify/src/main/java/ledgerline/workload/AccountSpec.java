package ledgerline.workload;

/** An account to create. */
public record AccountSpec(String id, String currency, boolean allowOverdraft) {}
