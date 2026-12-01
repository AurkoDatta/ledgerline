package ledgerline.checker;

import java.sql.Connection;
import java.sql.SQLException;

/** I2: every transfer has exactly one debit and one credit entry of its amount, and no entry is an orphan. */
final class I2Balance implements Invariant {

    static final String ID = "I2-balance";

    private static final String BAD_TRANSFERS = """
            SELECT t.id::text FROM ledger.transfer t
            WHERE (SELECT count(*) FROM ledger.entry e WHERE e.transfer_id = t.id) <> 2
               OR NOT EXISTS (SELECT 1 FROM ledger.entry e WHERE e.transfer_id = t.id AND e.direction = 'D'
                              AND e.account_id = t.debit_account_id AND e.amount = t.amount)
               OR NOT EXISTS (SELECT 1 FROM ledger.entry e WHERE e.transfer_id = t.id AND e.direction = 'C'
                              AND e.account_id = t.credit_account_id AND e.amount = t.amount)
            """;

    private static final String ORPHAN_ENTRIES = """
            SELECT e.id::text FROM ledger.entry e
            WHERE NOT EXISTS (SELECT 1 FROM ledger.transfer t WHERE t.id = e.transfer_id)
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
        Db.collect(c, BAD_TRANSFERS, findings, "I2.transfer-entries");
        Db.collect(c, ORPHAN_ENTRIES, findings, "I2.orphan-entry");
        long examined = Db.count(c, "SELECT count(*) FROM ledger.transfer");
        findings.stat("examined_transfers", examined);
        return findings.build(examined);
    }
}
