package ledgerline.harness.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class ScheduleGeneratorTest {

    private static final long WINDOW = 120_000;
    private static final Set<FaultKind> PROCESS = EnumSet.of(FaultKind.KILL, FaultKind.PAUSE);
    private static final Set<FaultKind> LINK =
            EnumSet.of(FaultKind.LATENCY, FaultKind.TIMEOUT, FaultKind.RESET_PEER, FaultKind.DOWN);
    private static final Set<FaultKind> BURST = EnumSet.of(FaultKind.DUPLICATE_BURST, FaultKind.REORDER_BURST);
    private static final Set<String> PROCESSES = Set.of("postgres", "api", "relay", "consumer");
    private static final Set<String> LINKS =
            Set.of("client_api", "api_pg", "relay_pg", "consumer_pg", "relay_kafka", "consumer_kafka");
    private static final Set<String> STREAMS = Set.of("both", "upstream", "downstream");

    private static List<List<FaultEntry>> thousandSchedules() {
        return LongStream.range(0, 1_000)
                .mapToObj(seed -> ScheduleGenerator.generate(seed, ScheduleConfig.defaults(WINDOW)))
                .toList();
    }

    @Test
    void atMostOneProcessFaultAndOneLinkFaultAreActiveWithAGapBetweenThem() {
        for (List<FaultEntry> schedule : thousandSchedules()) {
            for (Set<FaultKind> slot : List.of(PROCESS, LINK)) {
                List<FaultEntry> entries = schedule.stream().filter(e -> slot.contains(e.kind())).toList();
                for (int i = 1; i < entries.size(); i++) {
                    FaultEntry previous = entries.get(i - 1);
                    long gap = entries.get(i).atMs() - (previous.atMs() + previous.durationMs());
                    assertThat(gap).isBetween(1_000L, 5_000L);
                }
            }
        }
    }

    @Test
    void everyFaultEndsInsideTheWindow() {
        for (List<FaultEntry> schedule : thousandSchedules()) {
            assertThat(schedule).allSatisfy(e -> {
                assertThat(e.atMs()).isBetween(0L, WINDOW);
                assertThat(e.atMs() + e.durationMs()).isLessThanOrEqualTo(WINDOW);
            });
        }
    }

    @Test
    void durationsTargetsAndParamsStayInTheirRanges() {
        for (List<FaultEntry> schedule : thousandSchedules()) {
            schedule.forEach(ScheduleGeneratorTest::assertWellFormed);
        }
    }

    private static void assertWellFormed(FaultEntry e) {
        switch (e.kind()) {
            case KILL -> {
                assertThat(e.durationMs()).isBetween(2_000L, 10_000L);
                assertThat(e.params()).isEmpty();
            }
            case PAUSE -> {
                assertThat(e.durationMs()).isBetween(2_000L, 20_000L);
                assertThat(e.params()).isEmpty();
            }
            case LATENCY -> {
                assertThat(e.params()).containsOnlyKeys("latencyMs", "jitterMs", "stream");
                int latency = (Integer) e.params().get("latencyMs");
                assertThat(latency).isBetween(50, 2_000);
                assertThat((Integer) e.params().get("jitterMs")).isBetween(0, latency / 2);
            }
            case TIMEOUT -> {
                assertThat(e.params()).containsOnlyKeys("timeoutMs", "stream");
                assertThat((Integer) e.params().get("timeoutMs")).isBetween(1_000, 10_000);
            }
            case RESET_PEER -> assertThat(e.params()).containsOnlyKeys("stream");
            case DOWN -> assertThat(e.params()).isEmpty();
            case DUPLICATE_BURST, REORDER_BURST -> {
                assertThat(e.durationMs()).isZero();
                assertThat(e.params()).containsOnlyKeys("count");
                assertThat((Integer) e.params().get("count")).isBetween(10, 200);
                assertThat(e.target()).isEqualTo("ledger.transfer-posted.v1");
            }
        }
        if (PROCESS.contains(e.kind())) {
            assertThat(e.target()).isIn(PROCESSES);
        }
        if (LINK.contains(e.kind())) {
            assertThat(e.target()).isIn(LINKS);
            assertThat(e.durationMs()).isBetween(2_000L, 15_000L);
            if (e.params().containsKey("stream")) {
                assertThat((String) e.params().get("stream")).isIn(STREAMS);
            }
        }
    }

    @Test
    void entriesAreSortedByTimeThenKindName() {
        Comparator<FaultEntry> order =
                Comparator.comparingLong(FaultEntry::atMs).thenComparing(e -> e.kind().name());
        for (List<FaultEntry> schedule : thousandSchedules()) {
            assertThat(schedule).isSortedAccordingTo(order);
        }
    }

    @Test
    void sameSeedGivesEqualSchedulesAndByteIdenticalJson() {
        List<FaultEntry> first = ScheduleGenerator.generate(42, ScheduleConfig.defaults(WINDOW));
        List<FaultEntry> second = ScheduleGenerator.generate(42, ScheduleConfig.defaults(WINDOW));
        assertThat(second).isEqualTo(first);
        assertThat(ScheduleCodec.toJson(second)).isEqualTo(ScheduleCodec.toJson(first));
        assertThat(ScheduleGenerator.generate(43, ScheduleConfig.defaults(WINDOW))).isNotEqualTo(first);
    }

    @Test
    void onlyConfiguredKindsAppearAndTheDefaultUsesAllEight() {
        Set<FaultKind> seen = EnumSet.noneOf(FaultKind.class);
        thousandSchedules().forEach(s -> s.forEach(e -> seen.add(e.kind())));
        assertThat(seen).containsExactlyInAnyOrder(FaultKind.values());

        ScheduleConfig only = new ScheduleConfig(WINDOW, EnumSet.of(FaultKind.PAUSE, FaultKind.REORDER_BURST));
        assertThat(ScheduleGenerator.generate(7, only)).isNotEmpty()
                .allSatisfy(e -> assertThat(e.kind()).isIn(FaultKind.PAUSE, FaultKind.REORDER_BURST));
    }

    @Test
    void aWindowTooShortForAnyFaultGivesNoTimedFaults() {
        assertThat(ScheduleGenerator.generate(1, ScheduleConfig.defaults(2_000)))
                .allMatch(e -> BURST.contains(e.kind()));
    }

    @Test
    void rejectsANegativeWindow() {
        assertThatThrownBy(() -> ScheduleConfig.defaults(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
