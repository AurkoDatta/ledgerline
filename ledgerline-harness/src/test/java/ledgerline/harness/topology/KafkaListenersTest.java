package ledgerline.harness.topology;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class KafkaListenersTest {

    /** "localhost" can reach another process that holds the same port on 127.0.0.1 or ::1. */
    @Test
    void theHostListenerIsAdvertisedOnTheLoopbackAddress() {
        assertThat(KafkaListeners.brokerEnv(58231).get("KAFKA_ADVERTISED_LISTENERS"))
                .endsWith("HOST://127.0.0.1:58231");
    }
}
