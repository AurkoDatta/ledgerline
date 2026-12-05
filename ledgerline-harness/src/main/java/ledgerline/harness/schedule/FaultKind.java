package ledgerline.harness.schedule;

/** The fixed fault menu. KILL and PAUSE hit a process, the next four a network link, bursts the topic. */
public enum FaultKind { KILL, PAUSE, LATENCY, TIMEOUT, RESET_PEER, DOWN, DUPLICATE_BURST, REORDER_BURST }
