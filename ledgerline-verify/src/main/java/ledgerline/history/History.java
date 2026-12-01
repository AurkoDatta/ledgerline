package ledgerline.history;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** An immutable, ordered list of history events. */
public final class History {

    private final List<HistoryEvent> events;
    private final List<Attempt> attempts;
    private final boolean truncated;

    public History(List<HistoryEvent> events) {
        this(events, false);
    }

    /** {@code truncated} marks a history read from a file whose tail was lost, for example in a killed run. */
    public History(List<HistoryEvent> events, boolean truncated) {
        this.events = List.copyOf(events);
        this.attempts = pair(this.events);
        this.truncated = truncated;
    }

    public boolean truncated() {
        return truncated;
    }

    public List<HistoryEvent> events() {
        return events;
    }

    /** Attempts in the order of their invokes. */
    public List<Attempt> attempts() {
        return attempts;
    }

    /** A process has at most one operation open at a time, so completions pair with the last invoke. */
    private static List<Attempt> pair(List<HistoryEvent> events) {
        List<HistoryEvent> invokes = new ArrayList<>();
        Map<Integer, Integer> open = new HashMap<>();
        Map<Integer, HistoryEvent> completions = new HashMap<>();
        for (HistoryEvent event : events) {
            if (event.type() == EventType.INVOKE) {
                open.put(event.process(), invokes.size());
                invokes.add(event);
            } else {
                Integer index = open.remove(event.process());
                if (index == null) {
                    throw new IllegalArgumentException(
                            "completion without invoke on process " + event.process() + " at t=" + event.t());
                }
                HistoryEvent invoke = invokes.get(index);
                if (!invoke.f().equals(event.f()) || !invoke.key().equals(event.key())) {
                    throw new IllegalArgumentException("completion at t=" + event.t() + " on process "
                            + event.process() + " does not match its invoke (" + invoke.f() + " " + invoke.key()
                            + " vs " + event.f() + " " + event.key() + ")");
                }
                completions.put(index, event);
            }
        }
        List<Attempt> result = new ArrayList<>(invokes.size());
        for (int i = 0; i < invokes.size(); i++) {
            result.add(new Attempt(invokes.get(i), completions.get(i)));
        }
        return List.copyOf(result);
    }
}
