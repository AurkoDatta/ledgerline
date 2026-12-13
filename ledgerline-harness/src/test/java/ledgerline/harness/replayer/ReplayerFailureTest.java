package ledgerline.harness.replayer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** A replayer pointed at something that is not Kafka, as when another process answers on its port. */
class ReplayerFailureTest {

    @Test
    void aFailedBurstClosesItsClientsSoTheyStopReadingTheWrongEndpoint() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        List<Socket> open = new CopyOnWriteArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> answerWithAHugeMessageSize(server, connections, open));
            String address = "127.0.0.1:" + server.getLocalPort();

            try (Replayer replayer = new Replayer(address, "ledger.transfer-posted.v1")) {
                assertThatThrownBy(() -> replayer.duplicateBurst(1, 3)).isInstanceOf(RuntimeException.class);

                // Connections already in the accept queue are counted before the quiet period starts.
                Thread.sleep(500);
                int afterTheFailure = connections.get();
                Thread.sleep(3_000);
                assertThat(connections.get()).as("new connections after the failed burst").isEqualTo(afterTheFailure);
            }
        }
        for (Socket socket : open) {
            socket.close();
        }
    }

    /** Replies to each request with a 4-byte size far larger than what follows, like "HTTP" read as a size. */
    private static void answerWithAHugeMessageSize(ServerSocket server, AtomicInteger connections, List<Socket> open) {
        try {
            while (true) {
                Socket socket = server.accept();
                connections.incrementAndGet();
                open.add(socket);
                Thread.ofVirtual().start(() -> {
                    try {
                        socket.getInputStream().read(new byte[1024]);
                        socket.getOutputStream().write(ByteBuffer.allocate(4).putInt(64 * 1024 * 1024).array());
                        socket.getOutputStream().flush();
                        socket.shutdownOutput();
                    } catch (IOException ignored) {
                        // the client closed first
                    }
                });
            }
        } catch (IOException closed) {
            // the server socket was closed at the end of the test
        }
    }
}
