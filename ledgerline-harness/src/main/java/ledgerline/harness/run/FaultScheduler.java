package ledgerline.harness.run;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import ledgerline.harness.nemesis.Nemesis;
import ledgerline.harness.nemesis.Nemesis.ActiveFault;
import ledgerline.harness.schedule.FaultEntry;

/**
 * Plays a schedule against the nemesis: each entry is applied at its offset from the start of the
 * fault window and ended {@code durationMs} later. Every apply and end runs on its own thread,
 * because ending a kill waits until the process answers, and that can depend on a link fault that
 * another end is about to lift.
 */
final class FaultScheduler implements AutoCloseable {

    private final Nemesis nemesis;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final List<CompletableFuture<Void>> pending = new ArrayList<>();

    FaultScheduler(Nemesis nemesis) {
        this.nemesis = nemesis;
    }

    /** Schedules every entry, offsets counted from now. */
    synchronized void start(List<FaultEntry> schedule) {
        for (FaultEntry entry : schedule) {
            CompletableFuture<Void> done = new CompletableFuture<>();
            pending.add(done);
            timer.schedule(() -> Thread.ofVirtual().start(() -> applyThenEnd(entry, done)),
                    entry.atMs(), TimeUnit.MILLISECONDS);
        }
    }

    private void applyThenEnd(FaultEntry entry, CompletableFuture<Void> done) {
        try {
            ActiveFault fault = nemesis.apply(entry);
            if (entry.durationMs() > 0) {
                Thread.sleep(entry.durationMs());
            }
            nemesis.end(fault);
            done.complete(null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            done.completeExceptionally(e);
        } catch (RuntimeException e) {
            done.completeExceptionally(e);
        }
    }

    /**
     * Waits until every entry has been applied and ended, so heal never races an end that is still
     * restarting a process. Returns false if that did not happen in time.
     */
    boolean awaitAll(Duration timeout) throws InterruptedException {
        List<CompletableFuture<Void>> all;
        synchronized (this) {
            all = List.copyOf(pending);
        }
        try {
            CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (ExecutionException e) {
            // The nemesis logs its own failures; one that escaped still ended its entry.
            return true;
        } catch (TimeoutException e) {
            return false;
        }
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
