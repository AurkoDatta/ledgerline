package ledgerline.checker;

import java.sql.Connection;
import java.sql.SQLException;

/** I8: an account that may not overdraw never has a negative balance, now or at any point in its history. */
final class I8Overdraft implements Invariant {

    static final String ID = "I8-overdraft";

    private static final String NEGATIVE_ENTRIES = """
            SELECT e.account_id || ':' || e.account_seq FROM ledger.entry e
            JOIN ledger.account a ON a.id = e.account_id
            WHERE NOT a.allow_overdraft AND e.balance_after < 0
            """;

    private static final String NEGATIVE_ACCOUNTS = """
            SELECT id FROM ledger.account WHERE NOT allow_overdraft AND balance < 0
            """;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public CheckResult check(CheckContext ctx) {
        return Db.read(ctx.ledger(), this::check);
    }

    private CheckResult check(Connection c) throws SQLException {
        Findings findings = new Findings(ID);
        Db.collect(c, NEGATIVE_ENTRIES, findings, "I8.entry-negative");
        Db.collect(c, NEGATIVE_ACCOUNTS, findings, "I8.account-negative");
        return findings.build(Db.count(c, "SELECT count(*) FROM ledger.entry"));
    }
}
