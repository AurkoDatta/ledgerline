package ledgerline.history;

/** Receives history events as a run produces them. Implementations must be thread-safe. */
public interface HistorySink {

    void append(HistoryEvent event);

    /** A sink that forwards every event to this sink and then to {@code other}. */
    default HistorySink and(HistorySink other) {
        return event -> {
            append(event);
            other.append(event);
        };
    }
}
