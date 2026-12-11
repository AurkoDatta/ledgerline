package ledgerline.harness.nemesis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import eu.rekawek.toxiproxy.model.ToxicDirection;
import ledgerline.harness.nemesis.FaultLog.Phase;
import ledgerline.harness.schedule.FaultEntry;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.topology.Link;
import ledgerline.harness.topology.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FaultLogTest {

    @TempDir
    Path dir;

    @Test
    void writesOneSortedJsonLinePerAction() throws Exception {
        Path file = dir.resolve("faults.jsonl");
        AtomicLong clock = new AtomicLong(1500);
        try (FaultLog log = new FaultLog(file, clock::get)) {
            log.write(Phase.START, FaultKind.LATENCY, "api_pg", Map.of("stream", "both", "latencyMs", 200), null);
            clock.set(4200);
            log.write(Phase.END, FaultKind.KILL, "relay", Map.of(), "IllegalStateException: relay not ready");
            assertThat(log.anyError()).isTrue();
        }

        assertThat(Files.readAllLines(file)).containsExactly(
                "{\"error\":null,\"kind\":\"LATENCY\",\"params\":{\"latencyMs\":200,\"stream\":\"both\"},"
                        + "\"phase\":\"start\",\"t\":1500,\"target\":\"api_pg\"}",
                "{\"error\":\"IllegalStateException: relay not ready\",\"kind\":\"KILL\",\"params\":{},"
                        + "\"phase\":\"end\",\"t\":4200,\"target\":\"relay\"}");
    }

    @Test
    void noErrorMeansAnyErrorIsFalse() {
        try (FaultLog log = new FaultLog(dir.resolve("faults.jsonl"), () -> 0)) {
            log.write(Phase.START, FaultKind.PAUSE, "api", Map.of(), null);
            assertThat(log.anyError()).isFalse();
        }
    }

    @Test
    void streamSelectsTheToxicDirections() {
        assertThat(Nemesis.directions(entry(FaultKind.LATENCY, "client_api", Map.of("stream", "both"))))
                .containsExactly(ToxicDirection.UPSTREAM, ToxicDirection.DOWNSTREAM);
        assertThat(Nemesis.directions(entry(FaultKind.TIMEOUT, "client_api", Map.of("stream", "upstream"))))
                .containsExactly(ToxicDirection.UPSTREAM);
        assertThat(Nemesis.directions(entry(FaultKind.RESET_PEER, "client_api", Map.of("stream", "downstream"))))
                .containsExactly(ToxicDirection.DOWNSTREAM);
        assertThatThrownBy(() -> Nemesis.directions(entry(FaultKind.LATENCY, "client_api", Map.of("stream", "sideways"))))
                .hasMessageContaining("stream must be");
    }

    @Test
    void targetsResolveToProcessesAndFaultableLinks() {
        assertThat(Nemesis.process(entry(FaultKind.KILL, "consumer", Map.of()))).isEqualTo(Target.CONSUMER);
        assertThat(Nemesis.link(entry(FaultKind.DOWN, "relay_kafka", Map.of()))).isEqualTo(Link.RELAY_KAFKA);
        assertThatThrownBy(() -> Nemesis.process(entry(FaultKind.KILL, "kafka", Map.of())))
                .hasMessageContaining("needs a process target");
    }

    @ParameterizedTest
    @ValueSource(strings = {"checker_pg", "host_kafka"})
    void theHarnessOwnLinksNeverTakeFaults(String target) {
        assertThatThrownBy(() -> Nemesis.link(entry(FaultKind.DOWN, target, Map.of())))
                .hasMessageContaining("never gets faults");
    }

    @Test
    void everyFaultableLinkIsAScheduleTarget() {
        List<String> faultable = List.of(Link.values()).stream().filter(Link::faultable).map(Link::proxyName).toList();
        assertThat(faultable).containsExactlyInAnyOrder(
                "client_api", "api_pg", "relay_pg", "consumer_pg", "relay_kafka", "consumer_kafka");
    }

    static FaultEntry entry(FaultKind kind, String target, Map<String, Object> params) {
        return new FaultEntry(0, kind, target, 2000, params);
    }
}
