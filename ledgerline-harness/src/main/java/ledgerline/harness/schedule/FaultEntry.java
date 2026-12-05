package ledgerline.harness.schedule;

import java.util.Map;

/** One planned fault. atMs is from the start of the fault window. durationMs is 0 for bursts. */
public record FaultEntry(long atMs, FaultKind kind, String target, long durationMs, Map<String, Object> params) {}
