package ledgerline.checker;

import static org.assertj.core.api.Assertions.assertThat;

import ledgerline.support.ScratchLedger;
import org.junit.jupiter.api.Test;

class DerivedBalancesAndOverdraftTest extends CheckerTestBase {

    // I7

    @Test
    void i7PassesOnCleanDataWithoutAHistory() {
        CheckResult result = check("I7-derived-balances", null);
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.examined()).isEqualTo(3);
    }

    @Test
    void i7FailsWhenACachedBalanceDriftsFromItsEntries() {
        ScratchLedger.corrupt("UPDATE ledger.account SET balance = balance + 5 WHERE id = 'A'");
        CheckResult result = check("I7-derived-balances", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).contains(new Violation("I7.balance-mismatch", "A"));
        assertThat(result.hasViolation("I7.last-balance-after")).isTrue();
    }

    @Test
    void i7FailsWhenTheEntryCountDriftsFromEntrySeq() {
        ScratchLedger.corrupt("UPDATE ledger.account SET entry_seq = entry_seq + 1 WHERE id = 'A'");
        CheckResult result = check("I7-derived-balances", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).contains(new Violation("I7.seq-mismatch", "A"));
    }

    @Test
    void i7FailsWhenAccountSeqHasAGap() {
        ScratchLedger.corrupt("UPDATE ledger.entry SET account_seq = 5 WHERE account_id = 'A' AND account_seq = 3");
        CheckResult result = check("I7-derived-balances", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).contains(new Violation("I7.seq-gap", "A:5"));
    }

    @Test
    void i7FailsWhenTwoEntriesClaimTheSamePosition() {
        ScratchLedger.corrupt("ALTER TABLE ledger.entry DROP CONSTRAINT entry_account_seq_unique",
                "UPDATE ledger.entry SET account_seq = 2 WHERE account_id = 'A' AND account_seq = 3");
        assertThat(check("I7-derived-balances", null).hasViolation("I7.seq-gap")).isTrue();
    }

    @Test
    void i7FailsWhenBalanceAfterBreaksTheChain() {
        ScratchLedger.corrupt("UPDATE ledger.entry SET balance_after = balance_after + 7 WHERE account_id = 'B' AND account_seq = 1");
        CheckResult result = check("I7-derived-balances", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I7.balance-after-chain")).isTrue();
    }

    @Test
    void i7FailsWhenTheLastBalanceAfterDiffersFromTheAccountBalance() {
        ScratchLedger.corrupt("UPDATE ledger.account SET balance = balance - 1 WHERE id = 'B'");
        assertThat(check("I7-derived-balances", null).hasViolation("I7.last-balance-after")).isTrue();
    }

    // I8

    @Test
    void i8PassesOnCleanDataEvenThoughTheFundingAccountIsNegative() {
        CheckResult result = check("I8-overdraft", null);
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.examined()).isEqualTo(8);
    }

    @Test
    void i8FailsWhenAnEntryLeftANonOverdraftAccountNegative() {
        ScratchLedger.corrupt("UPDATE ledger.entry SET balance_after = -10 WHERE account_id = 'A' AND account_seq = 2");
        CheckResult result = check("I8-overdraft", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).contains(new Violation("I8.entry-negative", "A:2"));
    }

    @Test
    void i8FailsWhenANonOverdraftAccountEndsNegative() {
        ScratchLedger.corrupt("ALTER TABLE ledger.account DROP CONSTRAINT account_no_overdraft",
                "UPDATE ledger.account SET balance = -50 WHERE id = 'A'");
        CheckResult result = check("I8-overdraft", null);
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).contains(new Violation("I8.account-negative", "A"));
    }
}
