package ledgerline.transfer;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import ledgerline.account.Account;
import ledgerline.account.AccountRepository;
import ledgerline.account.AccountRepository.BalancePosition;
import ledgerline.idempotency.IdempotencyKeys;
import ledgerline.idempotency.IdempotencyKeys.StoredKey;
import ledgerline.mutation.MutationSwitches;
import ledgerline.transfer.PostingFailure.Kind;
import ledgerline.transfer.TransferRepository.Direction;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/**
 * Posts one transfer in one READ COMMITTED transaction. Lock order is always the idempotency key,
 * then both accounts in id order. Every decision is made before the first write, so a rejection is
 * stored and committed like a success and needs no rollback.
 *
 * <p>The transaction is driven by hand so that a failure before COMMIT ({@link Kind#NOT_APPLIED})
 * is never confused with a failure during or after it ({@link Kind#UNKNOWN}).
 */
@Service
public class PostingService {

    static final int CREATED = 201;
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final TransactionDefinition READ_COMMITTED = readCommitted();

    private final PlatformTransactionManager transactions;
    private final IdempotencyKeys keys;
    private final AccountRepository accounts;
    private final TransferRepository transfers;
    private final TransferBodies bodies;
    private final MutationSwitches mutations;
    private final Counter posted;

    public PostingService(PlatformTransactionManager transactions, IdempotencyKeys keys, AccountRepository accounts,
                          TransferRepository transfers, TransferBodies bodies, MutationSwitches mutations,
                          MeterRegistry meters) {
        this.transactions = transactions;
        this.keys = keys;
        this.accounts = accounts;
        this.transfers = transfers;
        this.bodies = bodies;
        this.mutations = mutations;
        this.posted = Counter.builder("ledgerline.transfers.posted")
                .description("Transfers committed by the posting transaction, not counting replays or rejections")
                .register(meters);
    }

    /**
     * @param key         the client's idempotency key
     * @param requestHash SHA-256 of the canonical request, 32 bytes
     * @throws PostingFailure when there is no definite outcome to return
     */
    public PostingOutcome post(String key, byte[] requestHash, TransferRequest request) {
        if (request.debitAccountId().equals(request.creditAccountId())) {
            throw new IllegalArgumentException("Debit and credit account must differ");
        }
        TransactionStatus tx = begin();
        PostingOutcome outcome;
        try {
            outcome = mutations.skipIdempotency()
                    ? apply(key, request, null)
                    : postUnderKey(key, requestHash, request);
        } catch (PostingFailure failure) {
            rollback(tx, failure);
            throw failure;
        } catch (RuntimeException e) {
            PostingFailure failure = new PostingFailure(Kind.NOT_APPLIED, e);
            rollback(tx, failure);
            throw failure;
        }
        commit(tx);
        if (outcome instanceof PostingOutcome.Posted) {
            posted.increment();
        }
        return outcome;
    }

    private PostingOutcome postUnderKey(String key, byte[] requestHash, TransferRequest request) {
        lockKey(key);
        Optional<StoredKey> stored = keys.find(key);
        if (stored.isPresent()) {
            return Arrays.equals(stored.get().requestHash(), requestHash)
                    ? new PostingOutcome.Replayed(stored.get().response())
                    : new PostingOutcome.KeyReused();
        }
        return apply(key, request, requestHash);
    }

    /** Decides and writes. With a null hash (the skip-idempotency mutation) no key row is stored. */
    private PostingOutcome apply(String key, TransferRequest request, byte[] requestHash) {
        List<Account> locked = accounts.lockInIdOrder(List.of(request.debitAccountId(), request.creditAccountId()));
        Optional<RejectionCode> rejection = decide(request, locked);
        if (rejection.isPresent()) {
            RejectionCode code = rejection.get();
            String body = bodies.rejected(code);
            StoredResponse response = requestHash == null
                    ? new StoredResponse(TransferBodies.UNPROCESSABLE, body)
                    : keys.store(key, requestHash, TransferBodies.UNPROCESSABLE, body, null);
            return new PostingOutcome.Rejected(code, response);
        }

        Transfer transfer = transfers.insert(key, request);
        for (Account account : locked) {
            Direction direction = account.id().equals(request.debitAccountId()) ? Direction.DEBIT : Direction.CREDIT;
            BalancePosition after = accounts.applyMovement(account.id(), direction.signed(request.amount()));
            transfers.insertEntry(transfer.id(), account.id(), direction, request.amount(),
                    after.entrySeq(), after.balance());
        }
        String body = bodies.posted(transfer);
        StoredResponse response = requestHash == null
                ? new StoredResponse(CREATED, body)
                : keys.store(key, requestHash, CREATED, body, transfer.id());
        transfers.insertOutbox(transfer.id(), TransferBodies.EVENT_TYPE, bodies.event(transfer));
        return new PostingOutcome.Posted(transfer, response);
    }

    private void lockKey(String key) {
        try {
            keys.lock(key);
        } catch (RuntimeException e) {
            throw new PostingFailure(isLockTimeout(e) ? Kind.KEY_IN_FLIGHT : Kind.NOT_APPLIED, e);
        }
    }

    private static Optional<RejectionCode> decide(TransferRequest request, List<Account> locked) {
        if (locked.size() != 2) {
            return Optional.of(RejectionCode.ACCOUNT_NOT_FOUND);
        }
        boolean sameCurrency = locked.stream().allMatch(a -> a.currency().equals(request.currency()));
        if (!sameCurrency) {
            return Optional.of(RejectionCode.CURRENCY_MISMATCH);
        }
        Account debit = locked.stream()
                .filter(a -> a.id().equals(request.debitAccountId()))
                .findFirst()
                .orElseThrow();
        if (!debit.allowOverdraft() && debit.balance() < request.amount()) {
            return Optional.of(RejectionCode.INSUFFICIENT_FUNDS);
        }
        return Optional.empty();
    }

    private TransactionStatus begin() {
        try {
            return transactions.getTransaction(READ_COMMITTED);
        } catch (RuntimeException e) {
            throw new PostingFailure(Kind.NOT_APPLIED, e);
        }
    }

    private void commit(TransactionStatus tx) {
        try {
            transactions.commit(tx);
        } catch (RuntimeException e) {
            throw new PostingFailure(Kind.UNKNOWN, e);
        }
    }

    /** COMMIT was never sent, so a failed rollback cannot change the outcome; keep it for diagnosis. */
    private void rollback(TransactionStatus tx, PostingFailure failure) {
        try {
            transactions.rollback(tx);
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    private static boolean isLockTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && LOCK_NOT_AVAILABLE.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private static TransactionDefinition readCommitted() {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return definition;
    }
}
