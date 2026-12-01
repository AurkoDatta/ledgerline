package ledgerline.transfer;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import ledgerline.account.Account;
import ledgerline.account.AccountRepository;
import ledgerline.account.AccountRepository.BalancePosition;
import ledgerline.idempotency.IdempotencyKeys;
import ledgerline.idempotency.IdempotencyKeys.StoredKey;
import ledgerline.transfer.TransferRepository.Direction;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts one transfer in one READ COMMITTED transaction. Lock order is always the idempotency key,
 * then both accounts in id order. Every decision is made before the first write, so a rejection is
 * stored and committed like a success and needs no rollback.
 */
@Service
public class PostingService {

    static final int CREATED = 201;

    private final IdempotencyKeys keys;
    private final AccountRepository accounts;
    private final TransferRepository transfers;
    private final TransferBodies bodies;

    public PostingService(IdempotencyKeys keys, AccountRepository accounts, TransferRepository transfers,
                          TransferBodies bodies) {
        this.keys = keys;
        this.accounts = accounts;
        this.transfers = transfers;
        this.bodies = bodies;
    }

    /**
     * @param key         the client's idempotency key
     * @param requestHash SHA-256 of the canonical request, 32 bytes
     */
    @Transactional
    public PostingOutcome post(String key, byte[] requestHash, TransferRequest request) {
        if (request.debitAccountId().equals(request.creditAccountId())) {
            throw new IllegalArgumentException("Debit and credit account must differ");
        }
        keys.lock(key);
        Optional<StoredKey> stored = keys.find(key);
        if (stored.isPresent()) {
            return Arrays.equals(stored.get().requestHash(), requestHash)
                    ? new PostingOutcome.Replayed(stored.get().response())
                    : new PostingOutcome.KeyReused();
        }

        List<Account> locked = accounts.lockInIdOrder(List.of(request.debitAccountId(), request.creditAccountId()));
        Optional<RejectionCode> rejection = decide(request, locked);
        if (rejection.isPresent()) {
            RejectionCode code = rejection.get();
            StoredResponse response = keys.store(key, requestHash, TransferBodies.UNPROCESSABLE,
                    bodies.rejected(code), null);
            return new PostingOutcome.Rejected(code, response);
        }

        Transfer transfer = transfers.insert(key, request);
        for (Account account : locked) {
            Direction direction = account.id().equals(request.debitAccountId()) ? Direction.DEBIT : Direction.CREDIT;
            BalancePosition after = accounts.applyMovement(account.id(), direction.signed(request.amount()));
            transfers.insertEntry(transfer.id(), account.id(), direction, request.amount(),
                    after.entrySeq(), after.balance());
        }
        StoredResponse response = keys.store(key, requestHash, CREATED, bodies.posted(transfer), transfer.id());
        return new PostingOutcome.Posted(transfer, response);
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
}
