package ledgerline.checker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import ledgerline.support.HistoryBuilder;
import ledgerline.support.ScratchLedger;
import org.junit.jupiter.api.Test;

class ConservationAndBalanceTest extends CheckerTestBase {

    // I1

    @Test
    void i1PassesOnCleanData() {
        CheckResult result = check("I1-conservation", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.violations()).isZero();
        assertThat(result.stats()).containsEntry("minted_total", 1500L);
    }

    @Test
    void i1FailsWhenEntriesDoNotNetToZero() {
        ScratchLedger.corrupt("INSERT INTO ledger.entry (transfer_id, account_id, direction, amount, account_seq, balance_after) "
                + "VALUES ('" + UUID.randomUUID() + "', 'A', 'C', 50, 99, 0)");
        CheckResult result = check("I1-conservation", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I1.entries-sum")).isTrue();
    }

    @Test
    void i1FailsWhenBalancesDoNotNetToZero() {
        ScratchLedger.corrupt("UPDATE ledger.account SET balance = balance + 5 WHERE id = 'A'");
        CheckResult result = check("I1-conservation", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I1.balances-sum")).isTrue();
    }

    @Test
    void i1FailsWhenCustomerBalancesDifferFromWhatTheClientMinted() {
        // The client believes one more mint was applied; the ledger never saw it.
        CheckResult result = check("I1-conservation",
                cleanHistory().ok("mint", "m-lost", "F", "A", 200, UUID.randomUUID()).build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I1.minted-total")).isTrue();
        assertThat(result.hasViolation("I1.entries-sum")).isFalse();
        assertThat(result.hasViolation("I1.balances-sum")).isFalse();
    }

    @Test
    void i1CountsAnIndefiniteMintOnlyWhenTheDatabaseHasIt() {
        CheckResult applied = check("I1-conservation", HistoryBuilder.history()
                .indefinite("mint", "m-A", "F", "A", 1000)
                .ok("mint", "m-B", "F", "B", 500, mintB)
                .ok("transfer", "t-1", "A", "B", 300, transfer1)
                .ok("transfer", "t-2", "B", "A", 100, transfer2)
                .build());
        assertThat(applied.status()).isEqualTo(Status.PASS);
        assertThat(applied.stats()).containsEntry("minted_total", 1500L);

        CheckResult notApplied = check("I1-conservation",
                cleanHistory().indefinite("mint", "m-never", "F", "A", 200).build());
        assertThat(notApplied.status()).isEqualTo(Status.PASS);
        assertThat(notApplied.stats()).containsEntry("minted_total", 1500L);
    }

    @Test
    void i1IsSkippedWithoutAHistory() {
        assertThat(check("I1-conservation", null).status()).isEqualTo(Status.SKIPPED);
    }

    // I2

    @Test
    void i2PassesOnCleanDataWithoutAHistory() {
        CheckResult result = check("I2-balance", null);
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.examined()).isEqualTo(4);
    }

    @Test
    void i2FailsWhenATransferLosesAnEntry() {
        ScratchLedger.corrupt("DELETE FROM ledger.entry WHERE transfer_id = '" + transfer1 + "' AND direction = 'C'");
        CheckResult result = check("I2-balance", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I2.transfer-entries")).isTrue();
        assertThat(result.examples()).extracting(Violation::subject).contains(transfer1.toString());
    }

    @Test
    void i2FailsWhenAnEntryAmountDiffersFromItsTransfer() {
        ScratchLedger.corrupt("UPDATE ledger.entry SET amount = amount + 1 WHERE transfer_id = '" + transfer1 + "' AND direction = 'D'");
        assertThat(check("I2-balance", null).hasViolation("I2.transfer-entries")).isTrue();
    }

    @Test
    void i2FailsWhenAnEntryHasNoTransfer() {
        ScratchLedger.corrupt("INSERT INTO ledger.entry (transfer_id, account_id, direction, amount, account_seq, balance_after) "
                + "VALUES ('" + UUID.randomUUID() + "', 'A', 'D', 5, 99, 0)");
        CheckResult result = check("I2-balance", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I2.orphan-entry")).isTrue();
    }
}
