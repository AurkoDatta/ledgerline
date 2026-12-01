package ledgerline.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import ledgerline.support.ScratchLedger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdbcNostroSourceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private UUID in;
    private UUID out;
    private UUID lateInDay;
    private UUID nextDay;
    private UUID unrelated;

    @BeforeEach
    void ledger() {
        ScratchLedger.reset();
        ScratchLedger.createAccount(JdbcNostroSource.NOSTRO_ACCOUNT_ID, true);
        ScratchLedger.createAccount("cust", true);
        ScratchLedger.createAccount("other", true);
        in = ScratchLedger.post("k-in", "cust", JdbcNostroSource.NOSTRO_ACCOUNT_ID, 700);
        out = ScratchLedger.post("k-out", JdbcNostroSource.NOSTRO_ACCOUNT_ID, "cust", 250);
        lateInDay = ScratchLedger.post("k-late", "cust", JdbcNostroSource.NOSTRO_ACCOUNT_ID, 5);
        nextDay = ScratchLedger.post("k-next", "cust", JdbcNostroSource.NOSTRO_ACCOUNT_ID, 9);
        unrelated = ScratchLedger.post("k-other", "cust", "other", 40);
        setPostedAt(in, "2026-12-01T00:00:00Z");
        setPostedAt(out, "2026-12-01T12:30:00.123456Z");
        setPostedAt(lateInDay, "2026-12-01T23:59:59.999999Z");
        setPostedAt(nextDay, "2026-12-02T00:00:00Z");
        setPostedAt(unrelated, "2026-12-01T10:00:00Z");
    }

    private static void setPostedAt(UUID transfer, String instant) {
        ScratchLedger.corrupt("UPDATE ledger.transfer SET posted_at = '" + instant + "' WHERE id = '" + transfer + "'");
    }

    @Test
    void returnsTheNostroEntriesPostedOnTheUtcDateOrderedByTime() {
        List<NostroMovement> movements = new JdbcNostroSource(ScratchLedger.checkerDataSource()).movementsOn(DAY);

        assertThat(movements).containsExactly(
                new NostroMovement(in, Instant.parse("2026-12-01T00:00:00Z"), Direction.C, 700, "USD"),
                new NostroMovement(out, Instant.parse("2026-12-01T12:30:00.123456Z"), Direction.D, 250, "USD"),
                new NostroMovement(lateInDay, Instant.parse("2026-12-01T23:59:59.999999Z"), Direction.C, 5, "USD"));
    }

    @Test
    void theNextDayHasItsOwnMovementAndAnEmptyDayHasNone() {
        JdbcNostroSource source = new JdbcNostroSource(ScratchLedger.checkerDataSource());

        assertThat(source.movementsOn(DAY.plusDays(1))).extracting(NostroMovement::transferId)
                .containsExactly(nextDay);
        assertThat(source.movementsOn(DAY.minusDays(1))).isEmpty();
    }

    @Test
    void feedsTheGeneratorWithoutAnyFurtherAdapter() {
        SettlementResult clean = SettlementGenerator.generate(
                new JdbcNostroSource(ScratchLedger.checkerDataSource()), DAY, 3L, java.util.Set.of());

        assertThat(clean.csv().lines().count()).isEqualTo(1 + 3);
        assertThat(clean.csv()).contains(in.toString(), out.toString(), lateInDay.toString())
                .doesNotContain(nextDay.toString(), unrelated.toString());
    }
}
