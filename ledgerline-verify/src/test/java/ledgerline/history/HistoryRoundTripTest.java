package ledgerline.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class HistoryRoundTripTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private static HistoryEvent invoke(long t, int process, String key) {
        return HistoryEvent.invoke(t, process, "transfer", key,
                MAPPER.createObjectNode().put("debit", "a").put("credit", "b").put("amount", 700));
    }

    @Test
    void writesOneJsonLinePerEventInTheDocumentedShape() throws IOException {
        Path file = dir.resolve("h.jsonl");
        try (HistoryWriter w = HistoryWriter.open(file)) {
            w.append(invoke(123, 17, "r3-000123"));
        }
        assertThat(Files.readAllLines(file)).containsExactly(
                "{\"t\":123,\"process\":17,\"type\":\"invoke\",\"f\":\"transfer\",\"key\":\"r3-000123\","
                        + "\"value\":{\"debit\":\"a\",\"credit\":\"b\",\"amount\":700}}");
    }

    @Test
    void roundTripsEveryEventTypeIncludingCodeAndHttp() throws IOException {
        List<HistoryEvent> events = List.of(
                invoke(1, 1, "k1"),
                HistoryEvent.complete(2, 1, EventType.OK, "transfer", "k1",
                        MAPPER.createObjectNode().put("transferId", "0193").put("replayed", false), null, 201),
                invoke(3, 2, "k2"),
                HistoryEvent.complete(4, 2, EventType.FAIL, "transfer", "k2", null, "INSUFFICIENT_FUNDS", 422),
                invoke(5, 3, "k3"),
                HistoryEvent.complete(6, 3, EventType.INFO, "transfer", "k3", null, "TIMEOUT", null));
        Path file = dir.resolve("h.jsonl");
        try (HistoryWriter w = HistoryWriter.open(file)) {
            events.forEach(w::append);
        }
        assertThat(HistoryReader.read(file).events()).isEqualTo(events);
    }

    @Test
    void roundTripsThroughGzip() throws IOException {
        Path file = dir.resolve("h.jsonl.gz");
        List<HistoryEvent> events = List.of(invoke(1, 1, "k1"), invoke(2, 2, "k2"));
        try (HistoryWriter w = HistoryWriter.open(file)) {
            events.forEach(w::append);
        }
        assertThat(HistoryReader.read(file).events()).isEqualTo(events);
    }

    @Test
    void concurrentWritersNeverInterleaveLines() throws Exception {
        Path file = dir.resolve("h.jsonl");
        int threads = 200;
        try (HistoryWriter w = HistoryWriter.open(file);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                int n = i;
                pool.submit(() -> {
                    for (int j = 0; j < 50; j++) {
                        w.append(invoke(n * 1000L + j, n, "k-" + n + "-" + j));
                    }
                });
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(HistoryReader.read(file).events()).hasSize(threads * 50);
    }

    @Test
    void pairsAttemptsPerProcessAndKeepsUnfinishedInvokes() {
        List<HistoryEvent> events = new ArrayList<>();
        events.add(invoke(1, 1, "k1"));
        events.add(invoke(2, 2, "k2"));
        events.add(HistoryEvent.complete(3, 1, EventType.OK, "transfer", "k1", null, null, 201));
        events.add(invoke(4, 1, "k3"));
        List<Attempt> attempts = new History(events).attempts();
        assertThat(attempts).hasSize(3);
        assertThat(attempts.get(0).invoke().key()).isEqualTo("k1");
        assertThat(attempts.get(0).completion().type()).isEqualTo(EventType.OK);
        assertThat(attempts.get(1).invoke().key()).isEqualTo("k2");
        assertThat(attempts.get(1).completion()).isNull();
        assertThat(attempts.get(1).outcome()).isEqualTo(EventType.INFO);
        assertThat(attempts.get(2).invoke().key()).isEqualTo("k3");
    }

    @Test
    void rejectsMalformedLines() throws IOException {
        Path file = dir.resolve("bad.jsonl");
        Files.writeString(file, "{\"t\":1,\"process\":1,\"type\":\"bogus\",\"f\":\"transfer\",\"key\":\"k\"}\n");
        assertThatThrownBy(() -> HistoryReader.read(file))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 1");
    }

    @Test
    void rejectsACompletionThatDoesNotMatchItsInvoke() {
        List<HistoryEvent> events = List.of(
                invoke(1, 1, "k1"),
                HistoryEvent.complete(2, 1, EventType.OK, "transfer", "other-key", null, null, 201));
        assertThatThrownBy(() -> new History(events))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match");
    }

    @Test
    void readsTheEventsBeforeATruncatedGzipTail() throws IOException {
        Path file = dir.resolve("killed.jsonl.gz");
        try (HistoryWriter w = HistoryWriter.open(file)) {
            for (int i = 0; i < 2000; i++) {
                w.append(invoke(i, i, "key-" + i));
            }
        }
        byte[] bytes = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(bytes, bytes.length - 40));
        History read = HistoryReader.read(file);
        assertThat(read.events().size()).isPositive().isLessThan(2000);
        assertThat(read.truncated()).isTrue();
    }

    @Test
    void flushMakesGzipEventsReadableWithoutClosing() throws IOException {
        Path file = dir.resolve("live.jsonl.gz");
        Path copy = dir.resolve("copy.jsonl.gz");
        try (HistoryWriter w = HistoryWriter.open(file)) {
            for (int i = 0; i < 50; i++) {
                w.append(invoke(i, i, "key-" + i));
            }
            w.flush();
            Files.copy(file, copy);
        }
        assertThat(HistoryReader.read(copy).events()).hasSize(50);
    }

    @Test
    void aCompleteFileIsNotTruncated() throws IOException {
        Path file = dir.resolve("whole.jsonl.gz");
        try (HistoryWriter w = HistoryWriter.open(file)) {
            w.append(invoke(1, 1, "k"));
        }
        assertThat(HistoryReader.read(file).truncated()).isFalse();
    }

    @Test
    void aBadLineInTheMiddleStillFailsAfterTruncationHandling() throws IOException {
        Path file = dir.resolve("bad-middle.jsonl.gz");
        try (var out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(("{\"t\":1,\"process\":1,\"type\":\"bogus\",\"f\":\"x\",\"key\":\"k\"}\n"
                    + "{\"t\":2,\"process\":1,\"type\":\"invoke\",\"f\":\"x\",\"key\":\"k\"}\n").getBytes());
        }
        assertThatThrownBy(() -> HistoryReader.read(file)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anEmptyGzipFileIsAnEmptyTruncatedHistory() throws IOException {
        Path file = dir.resolve("empty.jsonl.gz");
        Files.write(file, new byte[0]);
        History read = HistoryReader.read(file);
        assertThat(read.events()).isEmpty();
        assertThat(read.truncated()).isTrue();
    }

    @Test
    void aGzipFileCutInsideItsHeaderIsAnEmptyTruncatedHistory() throws IOException {
        Path whole = dir.resolve("whole.jsonl.gz");
        try (HistoryWriter w = HistoryWriter.open(whole)) {
            w.append(invoke(1, 1, "k"));
        }
        Path cut = dir.resolve("cut.jsonl.gz");
        Files.write(cut, java.util.Arrays.copyOf(Files.readAllBytes(whole), 5));
        History read = HistoryReader.read(cut);
        assertThat(read.events()).isEmpty();
        assertThat(read.truncated()).isTrue();
    }
}
