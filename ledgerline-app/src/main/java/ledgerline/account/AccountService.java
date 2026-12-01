package ledgerline.account;

import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accounts;

    public AccountService(AccountRepository accounts) {
        this.accounts = accounts;
    }

    /** Opens an account, idempotent by id: the same fields again is not an error, other fields are. */
    @Transactional
    public OpenAccountResult open(String id, String currency, boolean allowOverdraft) {
        Optional<Account> created = accounts.insertIfAbsent(id, currency, allowOverdraft);
        if (created.isPresent()) {
            return new OpenAccountResult.Created(created.get());
        }
        Account existing = accounts.find(id)
                .orElseThrow(() -> new IllegalStateException("Account " + id + " conflicted but is not visible"));
        boolean same = existing.currency().equals(currency) && existing.allowOverdraft() == allowOverdraft;
        return same ? new OpenAccountResult.AlreadyExists(existing) : new OpenAccountResult.ExistsDifferent(existing);
    }

    @Transactional(readOnly = true)
    public Optional<Account> find(String id) {
        return accounts.find(id);
    }
}
