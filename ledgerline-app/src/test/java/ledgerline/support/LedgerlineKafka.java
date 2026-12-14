package ledgerline.support;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;

/**
 * One single-node KRaft broker per test JVM, with broker auto-create off as in compose, so the relay
 * has to create its topic itself. Pausing keeps the mapped port, unlike a stop and start.
 */
public final class LedgerlineKafka {

    public static final String IMAGE = "apache/kafka:4.4.0";

    private static final KafkaContainer CONTAINER = start();

    private LedgerlineKafka() {
    }

    private static KafkaContainer start() {
        KafkaContainer container = new KafkaContainer(IMAGE) {
                    @Override
                    public String getHost() {
                        // Also names the advertised listener, so clients following metadata stay here.
                        return "127.0.0.1";
                    }
                }
                .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
        container.start();
        return container;
    }

    public static String bootstrapServers() {
        return CONTAINER.getBootstrapServers();
    }

    /** Freezes the broker: clients see no answers until {@link #unpause()}. */
    public static void pause() {
        DockerClientFactory.instance().client().pauseContainerCmd(CONTAINER.getContainerId()).exec();
    }

    public static void unpause() {
        DockerClientFactory.instance().client().unpauseContainerCmd(CONTAINER.getContainerId()).exec();
    }
}
