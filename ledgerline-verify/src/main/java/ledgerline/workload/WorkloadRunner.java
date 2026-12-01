package ledgerline.workload;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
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
     * two operations open at once. Returns how many requests ended in each outcome.
     */
    public static Map<Outcome, Long> runTransfers(LedgerClient client, Workload workload, int concurrency) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("concurrency must be at least 1");
        }
        BlockingQueue<Integer> processes = new ArrayBlockingQueue<>(concurrency);
        for (int i = 1; i <= concurrency; i++) {
            processes.add(i);
        }
        List<Future<Outcome>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (TransferSpec spec : workload.transfers()) {
                int process = takeProcess(processes);
                futures.add(pool.submit(() -> {
                    try {
                        return client.transfer(process, spec).outcome();
                    } finally {
                        processes.add(process);
                    }
                }));
            }
        }
        return count(futures);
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
