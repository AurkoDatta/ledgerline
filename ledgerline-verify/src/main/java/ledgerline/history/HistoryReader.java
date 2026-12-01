package ledgerline.history;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Reads a JSON Lines history, gzip-compressed when the name ends in {@code .gz}. A gzip file
 * that ends early, as one does when a run is killed, yields the events before the break, flagged
 * by {@link History#truncated()}.
 */
public final class HistoryReader {

    private HistoryReader() {}

    public static History read(Path file) throws IOException {
        EndTolerantStream tolerant = null;
        InputStream stream = Files.newInputStream(file);
        if (file.getFileName().toString().endsWith(".gz")) {
            try {
                tolerant = new EndTolerantStream(new GZIPInputStream(stream));
            } catch (EOFException noHeader) {
                // Killed before the first flush: the file is empty or ends inside the gzip header.
                stream.close();
                return new History(List.of(), true);
            }
            stream = tolerant;
        }
        List<HistoryEvent> events = new ArrayList<>();
        IllegalArgumentException badLastLine = null;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            int number = 0;
            while ((line = in.readLine()) != null) {
                number++;
                if (line.isBlank()) {
                    continue;
                }
                if (badLastLine != null) {
                    throw badLastLine;
                }
                try {
                    events.add(HistoryCodec.fromLine(line));
                } catch (RuntimeException e) {
                    badLastLine = new IllegalArgumentException("bad history line " + number + ": " + e.getMessage(), e);
                }
            }
        }
        boolean truncated = tolerant != null && tolerant.ended;
        if (badLastLine != null && !truncated) {
            throw badLastLine;
        }
        return new History(events, truncated);
    }

    /** Turns the end-of-stream error of a cut-off gzip file into a normal end, and remembers it. */
    private static final class EndTolerantStream extends FilterInputStream {

        boolean ended;

        EndTolerantStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            try {
                return super.read();
            } catch (EOFException e) {
                ended = true;
                return -1;
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            try {
                return super.read(buffer, offset, length);
            } catch (EOFException e) {
                ended = true;
                return -1;
            }
        }
    }
}
