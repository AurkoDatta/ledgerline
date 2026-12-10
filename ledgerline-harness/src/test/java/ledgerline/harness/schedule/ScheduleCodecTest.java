package ledgerline.harness.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ScheduleCodecTest {

    @Test
    void writesSortedKeys() {
        List<FaultEntry> schedule = List.of(new FaultEntry(
                1_500, FaultKind.LATENCY, "api_pg", 3_000, Map.of("stream", "both", "latencyMs", 100, "jitterMs", 5)));
        assertThat(ScheduleCodec.toJson(schedule)).isEqualTo("[{\"atMs\":1500,\"durationMs\":3000,\"kind\":\"LATENCY\","
                + "\"params\":{\"jitterMs\":5,\"latencyMs\":100,\"stream\":\"both\"},\"target\":\"api_pg\"}]");
    }

    @Test
    void roundTripsManyGeneratedSchedules() {
        for (long seed = 0; seed < 200; seed++) {
            List<FaultEntry> schedule = ScheduleGenerator.generate(seed, ScheduleConfig.defaults(120_000));
            assertThat(ScheduleCodec.fromJson(ScheduleCodec.toJson(schedule))).isEqualTo(schedule);
        }
    }

    @Test
    void rejectsUnknownKindsAndMissingFields() {
        assertThatThrownBy(() -> ScheduleCodec.fromJson(
                "[{\"atMs\":1,\"durationMs\":0,\"kind\":\"FIRE\",\"params\":{},\"target\":\"api\"}]"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScheduleCodec.fromJson("[{\"atMs\":1,\"kind\":\"KILL\"}]"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("durationMs");
        assertThatThrownBy(() -> ScheduleCodec.fromJson("{}")).isInstanceOf(IllegalArgumentException.class);
    }
}
