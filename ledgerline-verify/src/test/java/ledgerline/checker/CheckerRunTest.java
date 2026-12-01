package ledgerline.checker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import ledgerline.support.ScratchLedger;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CheckerRunTest extends CheckerTestBase {

    private CheckContext context(ledgerline.history.History history) {
        return new CheckContext(ScratchLedger.checkerDataSource(), Optional.empty(), history, RunInfo.unnamed());
    }

    @Test
    void cleanDataPassesEveryStage1Invariant() {
        CheckReport report = Checker.run(context(cleanHistory().build()), Invariants.STAGE1);
        assertThat(report.results()).extracting(CheckResult::invariantId).containsExactly(
                "I1-conservation", "I2-balance", "I3-idempotency", "I4-durability",
                "I5-indefinite", "I7-derived-balances", "I8-overdraft");
        assertThat(report.results()).allMatch(r -> r.status() == Status.PASS);
        assertThat(report.passed()).isTrue();
    }

    @Test
    void aSkippedInvariantIsNotAPass() {
        CheckReport report = Checker.run(context(null), Invariants.STAGE1);
        assertThat(report.result("I3-idempotency").status()).isEqualTo(Status.SKIPPED);
        assertThat(report.result("I2-balance").status()).isEqualTo(Status.PASS);
        assertThat(report.passed()).isFalse();
    }

    @Test
    void oneFailingInvariantFailsTheReport() {
        ScratchLedger.corrupt("UPDATE ledger.account SET entry_seq = 9 WHERE id = 'A'");
        CheckReport report = Checker.run(context(cleanHistory().build()), Invariants.STAGE1);
        assertThat(report.passed()).isFalse();
        assertThat(report.result("I7-derived-balances").status()).isEqualTo(Status.FAIL);
        assertThat(report.result("I2-balance").status()).isEqualTo(Status.PASS);
    }

    @Test
    void theCheckerRoleCannotWrite() {
        DataSource ds = ScratchLedger.checkerDataSource();
        assertThatThrownBy(() -> {
            try (var c = ds.getConnection(); var s = c.createStatement()) {
                s.execute("UPDATE ledger.account SET balance = 0");
            }
        }).hasMessageContaining("permission denied");
    }

    @Test
    void aBrokenConnectionPropagatesInsteadOfLookingLikeAPass() {
        PGSimpleDataSource wrong = new PGSimpleDataSource();
        wrong.setUrl(ScratchLedger.jdbcUrl());
        wrong.setUser("ledgerline_checker");
        wrong.setPassword("wrong");
        CheckContext ctx = new CheckContext(wrong, Optional.empty(), null, RunInfo.unnamed());
        assertThatThrownBy(() -> Checker.run(ctx, List.of(new I2Balance())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("I2-balance");
    }

    @Test
    void reportSerialisesToJson() throws Exception {
        ScratchLedger.corrupt("UPDATE ledger.account SET entry_seq = 9 WHERE id = 'A'");
        CheckReport report = Checker.run(context(cleanHistory().build()), Invariants.STAGE1);
        JsonNode json = new JsonMapper().readTree(report.toJson());
        JsonNode i7 = json.get("results").get(5);
        assertThat(i7.get("invariantId").asString()).isEqualTo("I7-derived-balances");
        assertThat(i7.get("status").asString()).isEqualTo("FAIL");
        assertThat(i7.get("examples").get(0).get("subCheck").asString()).isEqualTo("I7.seq-mismatch");
        assertThat(i7.get("stats").get("violations.I7.seq-mismatch").asLong()).isEqualTo(1);
    }

    @Test
    void anEmptyInvariantSetIsRejectedInsteadOfPassing() {
        assertThatThrownBy(() -> Checker.run(context(null), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTruncatedHistoryNeverPassesEvenWhenEveryInvariantDoes() {
        ledgerline.history.History whole = cleanHistory().build();
        ledgerline.history.History cut = new ledgerline.history.History(whole.events(), true);
        CheckReport report = Checker.run(context(cut), Invariants.STAGE1);
        assertThat(report.results()).allMatch(r -> r.status() == Status.PASS);
        assertThat(report.historyTruncated()).isTrue();
        assertThat(report.passed()).isFalse();
        assertThat(Checker.run(context(whole), Invariants.STAGE1).historyTruncated()).isFalse();
    }
}
