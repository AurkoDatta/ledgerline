package ledgerline.workload;

import java.util.ArrayList;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import ledgerline.client.LedgerClient;
import ledgerline.client.Outcome;
import ledgerline.client.RequestResult;

/** Executes a generated {@link Workload} through a {@link LedgerClient}. */
public final class WorkloadRunner {

    private static final int SETUP_PROCESS = 0;

    private WorkloadRunner() {}

    /**
     * Creates every account, then mints into the ordinary ones, one request at a time. Setup runs
     * before any fault, so anything but a clean success is an error.
     */
    public static void setup(LedgerClient client, Workload workload) {
        for (AccountSpec account : workload.accounts()) {
            requireApplied("create account " + account.id(), client.createAccount(SETUP_PROCESS, account));
        }
        for (TransferSpec mint : workload.mints()) {
            requireApplied("mint " + mint.key(), client.mint(SETUP_PROCESS, mint));
        }
    }

    /**
     * Sends every transfer from virtual threads with at most {@code concurrency} in flight. Each
     * in-flight request owns one process id from 1 to {@code concurrency}, so a process never has
     * two operations open at once. A transfer whose key is in {@link Workload#duplicateKeys()} is sent
     * twice at once on two processes, which needs a concurrency of at least 2. Returns how many requests
     * ended in each outcome.
     */
    public static Map<Outcome, Long> runTransfers(LedgerClient client, Workload workload, int concurrency) {
        return execute(client, workload, concurrency, null);
    }

    /**
     * Like {@link #runTransfers}, but stops starting new operations once {@code duration} has passed and
     * returns when the operations already in flight have finished, so nothing is left open. Transfers are
     * taken from the workload in order, so a shorter run executes a prefix of a longer one for the same seed.
     * A run also ends when the workload runs out of transfers.
     */
    public static Map<Outcome, Long> runFor(
            LedgerClient client, Workload workload, int concurrency, Duration duration) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        return execute(client, workload, concurrency, System.nanoTime() + duration.toNanos());
    }

    /** {@code deadlineNanos} is a {@link System#nanoTime()} value, or null for no deadline. */
    private static Map<Outcome, Long> execute(
            LedgerClient client, Workload workload, int concurrency, Long deadlineNanos) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("concurrency must be at least 1");
        }
        if (concurrency < 2 && !workload.duplicateKeys().isEmpty()) {
            throw new IllegalArgumentException("doubled submissions need a concurrency of at least 2");
        }
        BlockingQueue<Integer> processes = new ArrayBlockingQueue<>(concurrency);
        for (int i = 1; i <= concurrency; i++) {
            processes.add(i);
        }
        List<Future<Outcome>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (TransferSpec spec : workload.transfers()) {
                if (pastDeadline(deadlineNanos)) {
                    break;
                }
                List<Integer> owned = new ArrayList<>();
                owned.add(takeProcess(processes));
                if (workload.duplicateKeys().contains(spec.key())) {
                    owned.add(takeProcess(processes));
                }
                if (pastDeadline(deadlineNanos)) {
                    // Waiting for a free process ran past the deadline: start nothing.
                    processes.addAll(owned);
                    break;
                }
                CountDownLatch together = new CountDownLatch(owned.size());
                for (int process : owned) {
                    futures.add(pool.submit(() -> send(client, spec, process, together, processes)));
                }
            }
        }
        return count(futures);
    }

    private static Outcome send(
            LedgerClient client, TransferSpec spec, int process, CountDownLatch together,
            BlockingQueue<Integer> processes) {
        try {
            together.countDown();
            together.await();
            return client.transfer(process, spec).outcome();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted before sending " + spec.key(), e);
        } finally {
            processes.add(process);
        }
    }

    private static boolean pastDeadline(Long deadlineNanos) {
        return deadlineNanos != null && System.nanoTime() - deadlineNanos >= 0;
    }

    private static int takeProcess(BlockingQueue<Integer> processes) {
        try {
            return processes.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a free process", e);
        }
    }

    private static Map<Outcome, Long> count(List<Future<Outcome>> futures) {
        Map<Outcome, Long> counts = new EnumMap<>(Outcome.class);
        for (Future<Outcome> future : futures) {
            try {
                counts.merge(future.get(), 1L, Long::sum);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while collecting outcomes", e);
            } catch (ExecutionException e) {
                throw new IllegalStateException("a transfer task failed", e.getCause());
            }
        }
        return counts;
    }

    private static void requireApplied(String what, RequestResult result) {
        if (result.outcome() != Outcome.APPLIED) {
            throw new IllegalStateException(what + " ended " + result.outcome() + " (http " + result.httpStatus()
                    + ", " + result.code() + ")");
        }
    }
}
