package ledgerline.account;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

    private static final String COLUMNS = "id, currency, allow_overdraft, balance, entry_seq, created_at";

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts the account unless the id is taken. Returns the new row, or empty if it existed. */
    public Optional<Account> insertIfAbsent(String id, String currency, boolean allowOverdraft) {
        return jdbc.sql("""
                        INSERT INTO ledger.account (id, currency, allow_overdraft) VALUES (:id, :currency, :overdraft)
                        ON CONFLICT (id) DO NOTHING
                        RETURNING %s""".formatted(COLUMNS))
                .param("id", id)
                .param("currency", currency)
                .param("overdraft", allowOverdraft)
                .query(AccountRepository::map)
                .optional();
    }

    public Optional<Account> find(String id) {
        return jdbc.sql("SELECT %s FROM ledger.account WHERE id = :id".formatted(COLUMNS))
                .param("id", id)
                .query(AccountRepository::map)
                .optional();
    }

    /**
     * Locks the given accounts in id order, so two transfers between the same accounts always
     * take their locks in the same order and cannot deadlock. Missing ids are simply absent.
     */
    public List<Account> lockInIdOrder(Collection<String> ids) {
        return jdbc.sql("SELECT %s FROM ledger.account WHERE id IN (:ids) ORDER BY id FOR UPDATE".formatted(COLUMNS))
                .param("ids", ids)
                .query(AccountRepository::map)
                .list();
    }

    /** Applies a signed amount to the cached balance and returns the position after it. */
    public BalancePosition applyMovement(String id, long signedAmount) {
        return jdbc.sql("""
                        UPDATE ledger.account SET balance = balance + :amount, entry_seq = entry_seq + 1
                        WHERE id = :id RETURNING balance, entry_seq""")
                .param("amount", signedAmount)
                .param("id", id)
                .query((rs, n) -> new BalancePosition(rs.getLong("balance"), rs.getLong("entry_seq")))
                .single();
    }

    public record BalancePosition(long balance, long entrySeq) {
    }

    private static Account map(ResultSet rs, int rowNum) throws SQLException {
        return new Account(
                rs.getString("id"),
                rs.getString("currency"),
                rs.getBoolean("allow_overdraft"),
                rs.getLong("balance"),
                rs.getLong("entry_seq"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
