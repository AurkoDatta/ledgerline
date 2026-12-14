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

    @Test
    void namesTheAllowedKindsAndTargets() {
        String entry = "{\"atMs\":1,\"durationMs\":0,\"kind\":\"KILL\",\"params\":{},\"target\":\"api\"}";
        assertThatThrownBy(() -> ScheduleCodec.fromJson("[" + entry.replace("KILL", "FIRE") + "]"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("schedule kind must be one of KILL, PAUSE, LATENCY, TIMEOUT, RESET_PEER, DOWN, "
                        + "DUPLICATE_BURST, REORDER_BURST, got \"FIRE\"");
        for (String target : List.of("", "host_kafka", "API", "api_pg", "ledger.transfer-posted.v1")) {
            assertThatThrownBy(() -> ScheduleCodec.fromJson("[" + entry.replace("\"api\"", "\"" + target + "\"") + "]"))
                    .as(target)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("schedule target for KILL must be one of postgres, api, relay, consumer, got \""
                            + target + "\"");
        }
        assertThatThrownBy(() -> ScheduleCodec.fromJson("[" + entry.replace("KILL", "DOWN") + "]"))
                .hasMessage("schedule target for DOWN must be one of client_api, api_pg, relay_pg, consumer_pg, "
                        + "relay_kafka, consumer_kafka, got \"api\"");
        assertThatThrownBy(() -> ScheduleCodec.fromJson("[" + entry.replace("KILL", "REORDER_BURST") + "]"))
                .hasMessage("schedule target for REORDER_BURST must be one of ledger.transfer-posted.v1, got \"api\"");
    }

    @Test
    void rejectsValuesOfTheWrongShape() {
        String entry = "{\"atMs\":1,\"durationMs\":0,\"kind\":\"KILL\",\"params\":{},\"target\":\"api\"}";
        List<String> malformed = List.of(
                entry.replace("\"atMs\":1", "\"atMs\":-5"),
                entry.replace("\"atMs\":1", "\"atMs\":1.5"),
                entry.replace("\"atMs\":1", "\"atMs\":1.0"),
                entry.replace("\"atMs\":1", "\"atMs\":1e3"),
                entry.replace("\"durationMs\":0", "\"durationMs\":1.0"),
                entry.replace("\"atMs\":1", "\"atMs\":\"soon\""),
                entry.replace("\"atMs\":1", "\"atMs\":99999999999999999999"),
                entry.replace("\"durationMs\":0", "\"durationMs\":-1"),
                entry.replace("\"KILL\"", "5"),
                entry.replace("\"api\"", "42"),
                entry.replace("{}", "7"),
                "7");
        for (String element : malformed) {
            assertThatThrownBy(() -> ScheduleCodec.fromJson("[" + element + "]"))
                    .as(element)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
