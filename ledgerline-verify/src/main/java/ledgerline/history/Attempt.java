package ledgerline.history;

/** One invoke and its completion. A missing completion is an attempt that never reported back. */
public record Attempt(HistoryEvent invoke, HistoryEvent completion) {

    /** The attempt's outcome; an invoke with no completion is indefinite, like {@code info}. */
    public EventType outcome() {
        return completion == null ? EventType.INFO : completion.type();
    }

    public String key() {
        return invoke.key();
    }

    public String f() {
        return invoke.f();
    }
}
