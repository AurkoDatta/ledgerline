package ledgerline.checker;

import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** I1: entries net to zero, balances net to zero, and customer balances equal what was minted. */
final class I1Conservation implements Invariant {

    static final String ID = "I1-conservation";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public CheckResult check(CheckContext ctx) {
        if (ctx.history() == null) {
            return CheckResult.skipped(ID);
        }
        HistoryKeys history = HistoryKeys.of(ctx.history());
        return Db.read(ctx.ledger(), c -> check(c, history));
    }

    private CheckResult check(Connection c, HistoryKeys history) throws SQLException {
        Findings findings = new Findings(ID);
        String entriesSum = Db.scalar(c,
                "SELECT sum(CASE direction WHEN 'C' THEN amount ELSE -amount END) FROM ledger.entry");
        if (new BigDecimal(entriesSum).signum() != 0) {
            findings.add("I1.entries-sum", "sum=" + entriesSum);
        }
        String balancesSum = Db.scalar(c, "SELECT sum(balance) FROM ledger.account");
        if (new BigDecimal(balancesSum).signum() != 0) {
            findings.add("I1.balances-sum", "sum=" + balancesSum);
        }
        long minted = appliedMintTotal(c, history);
        String customerBalances = nonFundingBalance(c, history.fundingAccounts());
        if (new BigDecimal(customerBalances).compareTo(BigDecimal.valueOf(minted)) != 0) {
            findings.add("I1.minted-total", "balances=" + customerBalances + " minted=" + minted);
        }
        findings.stat("minted_total", minted);
        long examined = Db.count(c, "SELECT count(*) FROM ledger.entry");
        return findings.build(examined);
    }

    private static long appliedMintTotal(Connection c, HistoryKeys history) throws SQLException {
        Map<String, Integer> stored = TransferCounts.byKey(c);
        long total = 0;
        for (HistoryKeys.KeyInfo info : history.keys().values()) {
            if (!info.isMint()) {
                continue;
            }
            boolean applied = info.settled() ? info.ok : stored.getOrDefault(info.key, 0) > 0;
            if (applied) {
                total += info.amount();
            }
        }
        return total;
    }

    private static String nonFundingBalance(Connection c, Set<String> funding) throws SQLException {
        Array ids = c.createArrayOf("text", funding.toArray());
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT coalesce(sum(balance), 0) FROM ledger.account WHERE NOT (id = ANY (?))")) {
            ps.setArray(1, ids);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        } finally {
            ids.free();
        }
    }
}
