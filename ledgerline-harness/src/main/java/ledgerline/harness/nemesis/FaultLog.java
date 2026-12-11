package ledgerline.harness.nemesis;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;

import ledgerline.harness.schedule.FaultKind;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes faults.jsonl: one line per applied action, {@code {"error","kind","params","phase","t","target"}}
 * with sorted keys, {@code t} in ms since run start. Each line is flushed as it is written, so a run
 * that dies midway still leaves the faults it applied.
 */
public final class FaultLog implements AutoCloseable {

    public enum Phase {
        START("start"), END("end");

        private final String json;

        Phase(String json) {
            this.json = json;
        }
    }

    /** Keys come out sorted because every map written here is a TreeMap. */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BufferedWriter out;
    private final LongSupplier msSinceRunStart;
    private boolean anyError;

    public FaultLog(Path file, LongSupplier msSinceRunStart) {
        try {
            this.out = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        }
        this.msSinceRunStart = msSinceRunStart;
    }

    public synchronized void write(Phase phase, FaultKind kind, String target, Map<String, Object> params, String error) {
        Map<String, Object> line = new TreeMap<>();
        line.put("t", msSinceRunStart.getAsLong());
        line.put("phase", phase.json);
        line.put("kind", kind.name());
        line.put("target", target);
        line.put("params", params == null ? Map.of() : new TreeMap<>(params));
        line.put("error", error);
        if (error != null) {
            anyError = true;
        }
        try {
            out.write(JSON.writeValueAsString(line));
            out.newLine();
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot append to faults.jsonl", e);
        }
    }

    /** Records a heal step that failed outside any one fault's line. */
    public synchronized void markError() {
        anyError = true;
    }

    /** True once any fault failed to apply or heal: the run is then INCONCLUSIVE with reason nemesis. */
    public synchronized boolean anyError() {
        return anyError;
    }

    @Override
    public synchronized void close() {
        try {
            out.close();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot close faults.jsonl", e);
        }
    }
}
