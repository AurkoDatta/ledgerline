package ledgerline.history;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.GZIPOutputStream;

/**
 * Appends events to a JSON Lines file, gzip-compressed when the name ends in {@code .gz}. Safe to
 * call from many threads; the lock is a {@link ReentrantLock} so virtual threads do not pin.
 */
public final class HistoryWriter implements HistorySink, AutoCloseable {

    private final BufferedWriter out;
    private final ReentrantLock lock = new ReentrantLock();

    private HistoryWriter(BufferedWriter out) {
        this.out = out;
    }

    public static HistoryWriter open(Path file) throws IOException {
        OutputStream raw = Files.newOutputStream(file);
        OutputStream stream = file.getFileName().toString().endsWith(".gz") ? new GZIPOutputStream(raw, true) : raw;
        return new HistoryWriter(new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8)));
    }

    @Override
    public void append(HistoryEvent event) {
        String line = HistoryCodec.toLine(event);
        lock.lock();
        try {
            out.write(line);
            out.write('\n');
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            lock.unlock();
        }
    }

    /** Pushes buffered events to the file; call it before a point where the process may be killed. */
    public void flush() throws IOException {
        lock.lock();
        try {
            out.flush();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() throws IOException {
        lock.lock();
        try {
            out.close();
        } finally {
            lock.unlock();
        }
    }
}
