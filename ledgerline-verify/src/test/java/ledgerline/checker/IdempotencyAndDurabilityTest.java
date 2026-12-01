package ledgerline.checker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import ledgerline.support.HistoryBuilder;
import ledgerline.support.ScratchLedger;
import org.junit.jupiter.api.Test;

class IdempotencyAndDurabilityTest extends CheckerTestBase {

    // I3

    @Test
    void i3PassesOnCleanData() {
        CheckResult result = check("I3-idempotency", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.examined()).isEqualTo(4);
    }

    @Test
    void i3FailsWhenAKeyIsOnTwoTransfers() {
        // Same key posted twice with no key row, which is what the skip-idempotency switch does.
        ScratchLedger.post("t-1", "A", "B", 300, false);
        CheckResult result = check("I3-idempotency", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I3.duplicate-transfers")).isTrue();
        assertThat(result.examples()).contains(new Violation("I3.duplicate-transfers", "t-1"));
    }

    @Test
    void i3FailsWhenATransferHasNoKeyRow() {
        UUID orphan = ScratchLedger.post("t-orphan", "A", "B", 5, false);
        CheckResult result = check("I3-idempotency", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).contains(new Violation("I3.missing-key-row", orphan.toString()));
        assertThat(result.hasViolation("I3.duplicate-transfers")).isFalse();
    }

    @Test
    void i3FailsWhenTheHistoryReportsTwoTransfersForOneKey() {
        CheckResult result = check("I3-idempotency", cleanHistory()
                .ok("transfer", "t-1", "A", "B", 300, UUID.randomUUID()).build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I3.history-mismatch")).isTrue();
    }

    @Test
    void i3FailsWhenTheHistoryShowsAKeyBothAppliedAndRejected() {
        CheckResult result = check("I3-idempotency", cleanHistory()
                .rejected("transfer", "t-1", "A", "B", 300).build());
        assertThat(result.hasViolation("I3.history-mismatch")).isTrue();
    }

    @Test
    void i3ShowsDuplicateTransfersEvenWhenManyTransfersLackKeyRows() {
        for (int i = 0; i < 30; i++) {
            ScratchLedger.post("t-1", "A", "B", 1, false);
        }
        CheckResult result = check("I3-idempotency", cleanHistory().build());
        assertThat(result.examples()).hasSizeLessThanOrEqualTo(10);
        assertThat(result.examples()).extracting(Violation::subCheck)
                .contains("I3.duplicate-transfers", "I3.missing-key-row");
    }

    @Test
    void i3FailsWhenALedgerTransferHasAKeyNoRequestSent() {
        ScratchLedger.post("t-phantom", "A", "B", 5);
        CheckResult result = check("I3-idempotency", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).containsExactly(new Violation("I3.unknown-key", "t-phantom"));
    }

    @Test
    void i3IsSkippedWithoutAHistory() {
        assertThat(check("I3-idempotency", null).status()).isEqualTo(Status.SKIPPED);
    }

    // I4

    @Test
    void i4PassesWhenEveryAcknowledgedTransferExists() {
        CheckResult result = check("I4-durability", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.examined()).isEqualTo(4);
    }

    @Test
    void i4FailsWhenAnAcknowledgedTransferIsMissing() {
        UUID lost = UUID.randomUUID();
        CheckResult result = check("I4-durability",
                cleanHistory().ok("transfer", "t-lost", "A", "B", 10, lost).build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).containsExactly(new Violation("I4.missing-transfer", lost.toString()));
    }

    @Test
    void i4FailsWhenAnAcknowledgedTransferWasStoredWithAnotherAmount() {
        CheckResult result = check("I4-durability", HistoryBuilder.history()
                .ok("transfer", "t-1", "A", "B", 999, transfer1).build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I4.content-mismatch")).isTrue();
    }

    @Test
    void i4FailsWhenTheAcknowledgedIdIsStoredUnderAnotherKeyWithIdenticalContent() {
        UUID twin = ScratchLedger.post("t-twin", "A", "B", 300);
        CheckResult result = check("I4-durability", HistoryBuilder.history()
                .ok("transfer", "t-1", "A", "B", 300, twin).build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).extracting(Violation::subCheck).containsOnly("I4.content-mismatch");
    }

    @Test
    void i4FailsWhenTheDebitAccountDiffers() {
        assertContentMismatch(HistoryBuilder.history().ok("transfer", "t-1", "F", "B", 300, transfer1));
    }

    @Test
    void i4FailsWhenTheCreditAccountDiffers() {
        assertContentMismatch(HistoryBuilder.history().ok("transfer", "t-1", "A", "F", 300, transfer1));
    }

    @Test
    void i4FailsWhenTheCurrencyDiffers() {
        assertContentMismatch(HistoryBuilder.history().ok("transfer", "t-1", "A", "B", 300, "EUR", null, transfer1));
    }

    @Test
    void i4FailsWhenTheReferenceDiffers() {
        assertContentMismatch(HistoryBuilder.history().ok("transfer", "t-1", "A", "B", 300, "USD", "inv-9", transfer1));
    }

    @Test
    void i4PassesWhenEveryComparedFieldMatches() {
        UUID withReference = ScratchLedger.post("t-ref", "A", "B", 7);
        ScratchLedger.run("ALTER TABLE ledger.transfer DISABLE TRIGGER USER");
        ScratchLedger.run("UPDATE ledger.transfer SET reference = 'inv-1' WHERE id = '" + withReference + "'");
        CheckResult result = check("I4-durability", HistoryBuilder.history()
                .ok("transfer", "t-ref", "A", "B", 7, "USD", "inv-1", withReference).build());
        assertThat(result.status()).isEqualTo(Status.PASS);
    }

    private void assertContentMismatch(HistoryBuilder history) {
        CheckResult result = check("I4-durability", history.build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.examples()).extracting(Violation::subCheck).containsOnly("I4.content-mismatch");
    }

    @Test
    void i4FailsWhenTheAcknowledgedIdBelongsToAnotherKey() {
        CheckResult result = check("I4-durability", HistoryBuilder.history()
                .ok("transfer", "t-2", "B", "A", 100, transfer1).build());
        assertThat(result.hasViolation("I4.content-mismatch")).isTrue();
    }

    @Test
    void i4IgnoresAttemptsThatWereNotAcknowledged() {
        CheckResult result = check("I4-durability", cleanHistory()
                .indefinite("transfer", "t-x", "A", "B", 1).rejected("transfer", "t-y", "A", "B", 1).build());
        assertThat(result.status()).isEqualTo(Status.PASS);
    }

    @Test
    void i4IsSkippedWithoutAHistory() {
        assertThat(check("I4-durability", null).status()).isEqualTo(Status.SKIPPED);
    }

    // I5

    @Test
    void i5ResolvesEveryUnsettledKeyAndReportsTheCounts() {
        ScratchLedger.reject("t-rejected");
        CheckResult result = check("I5-indefinite", HistoryBuilder.history()
                .indefinite("transfer", "t-1", "A", "B", 300)
                .ok("transfer", "t-1", "A", "B", 300, transfer1)
                .indefinite("transfer", "t-2", "B", "A", 100)
                .indefinite("transfer", "t-never", "A", "B", 5)
                .rejected("transfer", "t-rejected", "A", "B", 99999)
                .build());
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.stats()).containsEntry("unsettled", 2L).containsEntry("applied", 1L)
                .containsEntry("not_applied", 1L);
    }

    @Test
    void i5ReportsZeroCountsOnAHistoryWithNothingIndefinite() {
        CheckResult result = check("I5-indefinite", cleanHistory().build());
        assertThat(result.status()).isEqualTo(Status.PASS);
        assertThat(result.stats()).containsEntry("unsettled", 0L).containsEntry("applied", 0L)
                .containsEntry("not_applied", 0L);
    }

    @Test
    void i5FailsWhenAnUnsettledKeyHasTwoTransfers() {
        ScratchLedger.post("t-dup", "A", "B", 5, false);
        ScratchLedger.post("t-dup", "A", "B", 5, false);
        CheckResult result = check("I5-indefinite", cleanHistory().indefinite("transfer", "t-dup", "A", "B", 5).build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I5.multiple-transfers")).isTrue();
    }

    @Test
    void i5FailsWhenAKeyTheServerRejectedHasATransfer() {
        CheckResult result = check("I5-indefinite", HistoryBuilder.history()
                .rejected("transfer", "t-1", "A", "B", 300).build());
        assertThat(result.status()).isEqualTo(Status.FAIL);
        assertThat(result.hasViolation("I5.rejected-but-applied")).isTrue();
    }

    @Test
    void i5IsSkippedWithoutAHistory() {
        assertThat(check("I5-indefinite", null).status()).isEqualTo(Status.SKIPPED);
    }
}
