package ledgerline.history;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/** Reads a JSON Lines history, gzip-compressed when the name ends in {@code .gz}. */
public final class HistoryReader {

    private HistoryReader() {}

    public static History read(Path file) throws IOException {
        List<HistoryEvent> events = new ArrayList<>();
        InputStream raw = Files.newInputStream(file);
        InputStream stream = file.getFileName().toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            int number = 0;
            while ((line = in.readLine()) != null) {
                number++;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    events.add(HistoryCodec.fromLine(line));
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("bad history line " + number + ": " + e.getMessage(), e);
                }
            }
        } catch (EOFException truncated) {
            // A run killed mid-write leaves a gzip stream without its end; keep the lines read so far.
        }
        return new History(events);
    }
}
