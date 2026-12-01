package ledgerline.recon;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class ReconcilerTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final UUID T1 = new UUID(0, 1);
    private static final UUID T2 = new UUID(0, 2);
    private static final UUID T3 = new UUID(0, 3);

    private static BankRow row(String ref, LocalDate date, long signed, UUID transfer) {
        return new BankRow(ref, date, signed, transfer);
    }

    private static LedgerMovement movement(UUID transfer, long signed) {
        return new LedgerMovement(transfer, DAY, signed);
    }

    @Test
    void identicalSidesMatchWithNoBreaks() {
        ReconReport report = Reconciler.reconcile(
                List.of(row("B1", DAY, 500, T1), row("B2", DAY, -700, T2)),
                List.of(movement(T1, 500), movement(T2, -700)));

        assertThat(report.matched()).isEqualTo(2);
        assertThat(report.breaks()).isEmpty();
        assertThat(report.driftAmount()).isZero();
        assertThat(report.rowCount()).isEqualTo(2);
    }

    @Test
    void ledgerMovementWithNoRowIsMissingInBank() {
        ReconReport report = Reconciler.reconcile(List.of(), List.of(movement(T1, -300)));

        assertThat(report.breaks()).containsExactly(
                new ReconBreak(BreakType.MISSING_IN_BANK, T1, null, -300L, null, DAY, null));
        assertThat(report.matched()).isZero();
        assertThat(report.driftAmount()).isEqualTo(300);
    }

    @Test
    void rowWithNoMovementIsMissingInLedger() {
        ReconReport report = Reconciler.reconcile(List.of(row("B9", DAY, 450, T1)), List.of());

        assertThat(report.breaks()).containsExactly(
                new ReconBreak(BreakType.MISSING_IN_LEDGER, T1, "B9", null, 450L, null, DAY));
        assertThat(report.driftAmount()).isEqualTo(450);
    }

    @Test
    void differingAmountIsAmountMismatchWithAbsoluteDifference() {
        ReconReport report = Reconciler.reconcile(List.of(row("B1", DAY, 530, T1)), List.of(movement(T1, 500)));

        assertThat(report.breaks()).containsExactly(
                new ReconBreak(BreakType.AMOUNT_MISMATCH, T1, "B1", 500L, 530L, DAY, DAY));
        assertThat(report.driftAmount()).isEqualTo(30);
        assertThat(report.matched()).isZero();
    }

    @Test
    void differingDateIsDateMismatchWithLedgerAmountAsDrift() {
        LocalDate next = DAY.plusDays(1);
        ReconReport report = Reconciler.reconcile(List.of(row("B1", next, 500, T1)), List.of(movement(T1, 500)));

        assertThat(report.breaks()).containsExactly(
                new ReconBreak(BreakType.DATE_MISMATCH, T1, "B1", 500L, 500L, DAY, next));
        assertThat(report.driftAmount()).isEqualTo(500);
    }

    @Test
    void onePairCanGiveBothAmountAndDateBreaks() {
        LocalDate previous = DAY.minusDays(1);
        ReconReport report = Reconciler.reconcile(List.of(row("B1", previous, 520, T1)), List.of(movement(T1, 500)));

        assertThat(report.breaks()).extracting(ReconBreak::type)
                .containsExactly(BreakType.AMOUNT_MISMATCH, BreakType.DATE_MISMATCH);
        assertThat(report.driftAmount()).isEqualTo(20 + 500);
        assertThat(report.matched()).isZero();
    }

    @Test
    void flippedDirectionIsAnAmountMismatchNotAFifthType() {
        // the ledger entry on the nostro is a D of 500; the file repeats the customer side as a C
        ReconReport report = Reconciler.reconcile(List.of(row("B1", DAY, 500, T1)), List.of(movement(T1, -500)));

        assertThat(report.breaks()).containsExactly(
                new ReconBreak(BreakType.AMOUNT_MISMATCH, T1, "B1", -500L, 500L, DAY, DAY));
        assertThat(report.driftAmount()).isEqualTo(1000);
    }

    @Test
    void breaksAreOrderedByTypeThenTransferRefThenBankRef() {
        LocalDate next = DAY.plusDays(1);
        ReconReport report = Reconciler.reconcile(
                List.of(row("B3", DAY, 10, T3), row("B1", next, 20, T1), row("B2", DAY, 99, T2)),
                List.of(movement(T1, 20), movement(T2, 98), movement(new UUID(0, 9), 5),
                        movement(new UUID(0, 8), 6)));

        assertThat(report.breaks()).extracting(ReconBreak::type, ReconBreak::transferRef).containsExactly(
                org.assertj.core.groups.Tuple.tuple(BreakType.MISSING_IN_BANK, new UUID(0, 8)),
                org.assertj.core.groups.Tuple.tuple(BreakType.MISSING_IN_BANK, new UUID(0, 9)),
                org.assertj.core.groups.Tuple.tuple(BreakType.MISSING_IN_LEDGER, T3),
                org.assertj.core.groups.Tuple.tuple(BreakType.AMOUNT_MISMATCH, T2),
                org.assertj.core.groups.Tuple.tuple(BreakType.DATE_MISMATCH, T1));
    }

    @Test
    void matchedCountsOnlyPairsWithoutBreaks() {
        ReconReport report = Reconciler.reconcile(
                List.of(row("B1", DAY, 5, T1), row("B2", DAY, 6, T2), row("B3", DAY, 7, T3)),
                List.of(movement(T1, 5), movement(T2, 66), movement(T3, 7)));

        assertThat(report.matched()).isEqualTo(2);
        assertThat(report.breaks()).hasSize(1);
    }

    @Test
    void anEmptyDayIsClean() {
        ReconReport report = Reconciler.reconcile(List.of(), List.of());

        assertThat(report.breaks()).isEmpty();
        assertThat(report.matched()).isZero();
        assertThat(report.driftAmount()).isZero();
    }

    @Test
    void entryDirectionMapsToTheNostrosOwnSign() {
        // D on the nostro leaves money out of it (negative); C brings money in (positive)
        assertThat(Direction.fromEntry('D').signed(500)).isEqualTo(-500);
        assertThat(Direction.fromEntry('C').signed(500)).isEqualTo(500);
    }

    @Test
    void breaksOfOneTypeAreOrderedByTransferRefAsText() {
        // 8000... is a negative signed long, so UUID.compareTo would put it first; canonical order puts 0000... first
        UUID high = UUID.fromString("80000000-0000-0000-0000-000000003039");
        UUID low = UUID.fromString("00000000-0000-0000-0000-000000003039");

        ReconReport report = Reconciler.reconcile(
                List.of(row("SAME", DAY, 5, high), row("SAME", DAY, 5, low)), List.of());

        assertThat(report.breaks()).extracting(ReconBreak::transferRef).containsExactly(low, high);
    }

    @Test
    void aTotalDriftPastLongMaxIsRefusedNotWrapped() {
        long cap = 1_000_000_000_000_000L;
        List<BankRow> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 9_300; i++) {
            rows.add(row("B" + i, DAY, cap, new UUID(0, i)));
        }

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> Reconciler.reconcile(rows, List.of()))
                .isInstanceOfSatisfying(ledgerline.api.ApiProblem.class,
                        e -> assertThat(e.toProblem().status()).isEqualTo(400));
    }

    @Test
    void aTotalDriftJustUnderTheLimitIsReported() {
        long cap = 1_000_000_000_000_000L;
        List<BankRow> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 9_000; i++) {
            rows.add(row("B" + i, DAY, cap, new UUID(0, i)));
        }

        assertThat(Reconciler.reconcile(rows, List.of()).driftAmount()).isEqualTo(9_000L * cap);
    }
}
