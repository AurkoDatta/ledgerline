package ledgerline.transfer;

import static ledgerline.transfer.PostingFixture.fundedAccount;
import static ledgerline.transfer.PostingFixture.hash;
import static ledgerline.transfer.PostingFixture.key;
import static ledgerline.transfer.PostingFixture.usd;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import ledgerline.account.AccountService;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Concurrency on real Postgres. Posts follow the client contract: a definite not_applied failure or
 * a key still in flight is retried with the same key, so a slow runner that hits the 2 s pool or lock
 * timeout does not fail a test. A deadlock is never retried: it fails the test at once.
 */
class PostingConcurrencyIT extends PostgresIntegrationTest {

    private static final int THREADS = 24;
    private static final int MAX_ATTEMPTS = 10;
    private static final String DEADLOCK_DETECTED = "40P01";

    @Autowired
    PostingService posting;

    @Autowired
    AccountService accounts;

    @Autowired
    JdbcClient jdbc;

    @Test
    void oppositeTransfersBetweenTwoAccountsNeverDeadlock() throws Exception {
        String a = fundedAccount(accounts, posting, 1_000_000);
        String b = fundedAccount(accounts, posting, 1_000_000);
        int perThread = 25;

        List<PostingOutcome> outcomes = runConcurrently(THREADS, thread -> () -> {
            List<PostingOutcome> mine = new ArrayList<>();
            for (int i = 0; i < perThread; i++) {
                boolean forward = (thread + i) % 2 == 0;
                mine.add(postWithRetry(key(), forward ? usd(a, b, 3) : usd(b, a, 3)));
            }
            return mine;
        });

        assertThat(outcomes).hasSize(THREADS * perThread).allMatch(o -> o instanceof PostingOutcome.Posted);
        assertThat(accounts.find(a).orElseThrow().balance()).isEqualTo(1_000_000);
        assertThat(accounts.find(b).orElseThrow().balance()).isEqualTo(1_000_000);
        assertEntryHistoryIsConsistent(a);
        assertEntryHistoryIsConsistent(b);
    }

    @Test
    void concurrentDebitsCannotOverdrawANonOverdraftAccount() throws Exception {
        int affordable = 10;
        long amount = 100;
        String debit = fundedAccount(accounts, posting, affordable * amount);
        String credit = fundedAccount(accounts, posting, 0);

        List<PostingOutcome> outcomes = runConcurrently(THREADS * 2,
                thread -> () -> List.of(postWithRetry(key(), usd(debit, credit, amount))));

        assertThat(outcomes).filteredOn(o -> o instanceof PostingOutcome.Posted).hasSize(affordable);
        assertThat(outcomes).filteredOn(o -> o instanceof PostingOutcome.Rejected r
                && r.code() == RejectionCode.INSUFFICIENT_FUNDS).hasSize(THREADS * 2 - affordable);
        assertThat(accounts.find(debit).orElseThrow().balance()).isZero();
        assertThat(minBalanceAfter(debit)).isGreaterThanOrEqualTo(0);
        assertEntryHistoryIsConsistent(debit);
    }

    @Test
    void concurrentRequestsWithOneKeyPostOneTransfer() throws Exception {
        String debit = fundedAccount(accounts, posting, 1000);
        String credit = fundedAccount(accounts, posting, 0);
        String key = key();
        TransferRequest request = usd(debit, credit, 10);

        List<PostingOutcome> outcomes = runConcurrently(20,
                thread -> () -> List.of(postWithRetry(key, request)));

        assertThat(outcomes).filteredOn(o -> o instanceof PostingOutcome.Posted).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof PostingOutcome.Replayed).hasSize(19);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger.transfer WHERE idempotency_key = :key")
                .param("key", key).query(Long.class).single()).isEqualTo(1);
        assertThat(accounts.find(debit).orElseThrow().balance()).isEqualTo(990);
    }

    /** Retries what the contract says is safe to retry; rethrows a deadlock and anything else. */
    private PostingOutcome postWithRetry(String key, TransferRequest request) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return posting.post(key, hash(request), request);
            } catch (PostingFailure failure) {
                boolean retryable = failure.kind() != PostingFailure.Kind.UNKNOWN && !isDeadlock(failure);
                if (!retryable || attempt == MAX_ATTEMPTS) {
                    throw failure;
                }
                Thread.sleep(50L * attempt);
            }
        }
    }

    private static boolean isDeadlock(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && DEADLOCK_DETECTED.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private static List<PostingOutcome> runConcurrently(int threads, Worker worker) throws Exception {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<PostingOutcome>>> futures = IntStream.range(0, threads)
                    .mapToObj(t -> pool.submit(worker.task(t)))
                    .toList();
            List<PostingOutcome> all = new ArrayList<>();
            for (Future<List<PostingOutcome>> f : futures) {
                all.addAll(f.get());
            }
            return all;
        }
    }

    @FunctionalInterface
    private interface Worker {
        Callable<List<PostingOutcome>> task(int thread);
    }

    /** Entries run 1..n with no gaps, each balance_after follows from the previous, and the cache matches. */
    private void assertEntryHistoryIsConsistent(String accountId) {
        List<Map<String, Object>> rows = jdbc.sql("""
                        SELECT account_seq, direction, amount, balance_after
                        FROM ledger.entry WHERE account_id = :id ORDER BY account_seq""")
                .param("id", accountId)
                .query()
                .listOfRows();
        long balance = 0;
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            long amount = (Long) row.get("amount");
            balance += "C".equals(row.get("direction")) ? amount : -amount;
            assertThat(row.get("account_seq")).isEqualTo((long) i + 1);
            assertThat(row.get("balance_after")).isEqualTo(balance);
        }
        assertThat(accounts.find(accountId).orElseThrow().balance()).isEqualTo(balance);
        assertThat(accounts.find(accountId).orElseThrow().entrySeq()).isEqualTo(rows.size());
    }

    private long minBalanceAfter(String accountId) {
        return jdbc.sql("SELECT min(balance_after) FROM ledger.entry WHERE account_id = :id")
                .param("id", accountId)
                .query(Long.class)
                .single();
    }
}
