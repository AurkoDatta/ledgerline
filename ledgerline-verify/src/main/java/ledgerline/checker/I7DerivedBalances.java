package ledgerline.checker;

import java.sql.Connection;
import java.sql.SQLException;

/** I7: the cached balance and entry count of each account match what its entries say. */
final class I7DerivedBalances implements Invariant {

    static final String ID = "I7-derived-balances";

    private static final String SIGNED = "CASE e.direction WHEN 'C' THEN e.amount ELSE -e.amount END";

    private static final String BALANCE_MISMATCH = """
            SELECT a.id FROM ledger.account a
            WHERE a.balance <> coalesce((SELECT sum(%s) FROM ledger.entry e WHERE e.account_id = a.id), 0)
            """.formatted(SIGNED);

    private static final String SEQ_MISMATCH = """
            SELECT a.id FROM ledger.account a
            WHERE a.entry_seq <> (SELECT count(*) FROM ledger.entry e WHERE e.account_id = a.id)
            """;

    /** account_seq must run 1..n in order, so the row number of each entry equals its sequence. */
    private static final String SEQ_GAP = """
            SELECT account_id || ':' || account_seq FROM (
                SELECT account_id, account_seq,
                       row_number() OVER (PARTITION BY account_id ORDER BY account_seq) AS expected
                FROM ledger.entry) s
            WHERE account_seq <> expected
            """;

    private static final String CHAIN = """
            SELECT account_id || ':' || account_seq FROM (
                SELECT e.account_id, e.account_seq, e.balance_after,
                       coalesce(lag(e.balance_after) OVER w, 0) + (%s) AS expected
                FROM ledger.entry e
                WINDOW w AS (PARTITION BY e.account_id ORDER BY e.account_seq)) s
            WHERE balance_after <> expected
            """.formatted(SIGNED);

    private static final String LAST_BALANCE_AFTER = """
            SELECT a.id FROM ledger.account a
            JOIN LATERAL (SELECT e.balance_after FROM ledger.entry e WHERE e.account_id = a.id
                          ORDER BY e.account_seq DESC LIMIT 1) last ON true
            WHERE last.balance_after <> a.balance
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
        Db.collect(c, BALANCE_MISMATCH, findings, "I7.balance-mismatch");
        Db.collect(c, SEQ_MISMATCH, findings, "I7.seq-mismatch");
        Db.collect(c, SEQ_GAP, findings, "I7.seq-gap");
        Db.collect(c, CHAIN, findings, "I7.balance-after-chain");
        Db.collect(c, LAST_BALANCE_AFTER, findings, "I7.last-balance-after");
        return findings.build(Db.count(c, "SELECT count(*) FROM ledger.account"));
    }
}
