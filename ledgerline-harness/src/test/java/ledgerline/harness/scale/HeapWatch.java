package ledgerline.harness.scale;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

import com.sun.management.GarbageCollectionNotificationInfo;

/**
 * Measures live heap: the heap in use right after each garbage collection, which is what a piece of
 * code really holds. Plain "used" heap climbs with garbage toward the maximum and says little.
 */
final class HeapWatch implements AutoCloseable {

    private final AtomicLong peakAfterGc = new AtomicLong();
    private final NotificationListener listener = (notification, handback) -> {
        if (GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
            GarbageCollectionNotificationInfo info =
                    GarbageCollectionNotificationInfo.from((CompositeData) notification.getUserData());
            long live = heapOnly(info.getGcInfo().getMemoryUsageAfterGc());
            peakAfterGc.accumulateAndGet(live, Math::max);
        }
    };

    HeapWatch() {
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            ((NotificationEmitter) gc).addNotificationListener(listener, null, null);
        }
    }

    /** What one measured step held: live heap at its peak, and how long it took. */
    record Measure<T>(T value, long liveBeforeBytes, long livePeakBytes, long millis) {
        long aboveBeforeMiB() {
            return Math.max(0, livePeakBytes - liveBeforeBytes) >> 20;
        }
    }

    /**
     * Collects first so the step starts from what is really live, then runs it and keeps the highest
     * after-collection heap seen while it ran, including one forced collection while its result is
     * still held.
     */
    <T> Measure<T> measure(Supplier<T> step) {
        long before = liveNow();
        peakAfterGc.set(before);
        long started = System.nanoTime();
        T value = step.get();
        long millis = (System.nanoTime() - started) / 1_000_000;
        long end = liveNow();
        return new Measure<>(value, before, Math.max(peakAfterGc.get(), end), millis);
    }

    static long liveNow() {
        System.gc();
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    static long maxHeapMiB() {
        return Runtime.getRuntime().maxMemory() >> 20;
    }

    private static long heapOnly(Map<String, MemoryUsage> pools) {
        long total = 0;
        for (Map.Entry<String, MemoryUsage> pool : pools.entrySet()) {
            String name = pool.getKey();
            if (name.contains("Eden") || name.contains("Survivor") || name.contains("Old Gen")) {
                total += pool.getValue().getUsed();
            }
        }
        return total;
    }

    @Override
    public void close() {
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            try {
                ((NotificationEmitter) gc).removeNotificationListener(listener);
            } catch (javax.management.ListenerNotFoundException e) {
                // Already gone.
            }
        }
    }
}
