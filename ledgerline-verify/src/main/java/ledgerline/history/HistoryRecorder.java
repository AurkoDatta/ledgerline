package ledgerline.history;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/** Keeps events in memory, in the order they were appended. */
public final class HistoryRecorder implements HistorySink {

    private final List<HistoryEvent> events = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public void append(HistoryEvent event) {
        lock.lock();
        try {
            events.add(event);
        } finally {
            lock.unlock();
        }
    }

    public History toHistory() {
        lock.lock();
        try {
            return new History(events);
        } finally {
            lock.unlock();
        }
    }
}
