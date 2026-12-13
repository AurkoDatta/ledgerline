package ledgerline.harness.topology;

import java.util.Map;

/**
 * Broker listeners. A Kafka client reconnects to the address advertised for the listener it
 * bootstrapped on, so each proxied client gets a listener advertised as its own proxy: the relay and
 * the consumer stay on their links, and the host reaches the broker only through {@code host_kafka}.
 */
final class KafkaListeners {

    static final int INTERNAL_PORT = 19092;
    static final int RELAY_PORT = 19093;
    static final int CONSUMER_PORT = 19094;
    static final int HOST_PORT = 19095;
    static final int CONTROLLER_PORT = 19096;

    private KafkaListeners() {
    }

    /** Environment for apache/kafka:4.4.0, given the host's mapped port of {@code host_kafka}. */
    static Map<String, String> brokerEnv(int hostKafkaMappedPort) {
        return Map.ofEntries(
                Map.entry("KAFKA_NODE_ID", "1"),
                Map.entry("KAFKA_PROCESS_ROLES", "broker,controller"),
                Map.entry("KAFKA_LISTENERS", "INTERNAL://:" + INTERNAL_PORT + ",RELAY://:" + RELAY_PORT
                        + ",CONSUMER://:" + CONSUMER_PORT + ",HOST://:" + HOST_PORT
                        + ",CONTROLLER://:" + CONTROLLER_PORT),
                Map.entry("KAFKA_ADVERTISED_LISTENERS", "INTERNAL://kafka:" + INTERNAL_PORT
                        + ",RELAY://" + Link.RELAY_KAFKA.inNetworkAddress()
                        + ",CONSUMER://" + Link.CONSUMER_KAFKA.inNetworkAddress()
                        + ",HOST://" + HarnessTopology.LOOPBACK + ":" + hostKafkaMappedPort),
                Map.entry("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP",
                        "INTERNAL:PLAINTEXT,RELAY:PLAINTEXT,CONSUMER:PLAINTEXT,HOST:PLAINTEXT,CONTROLLER:PLAINTEXT"),
                Map.entry("KAFKA_INTER_BROKER_LISTENER_NAME", "INTERNAL"),
                Map.entry("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER"),
                Map.entry("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:" + CONTROLLER_PORT),
                Map.entry("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1"),
                Map.entry("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1"),
                Map.entry("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1"),
                Map.entry("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0"),
                Map.entry("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false"),
                // The 9 s default took 11.8 s from start to ready in the spike; 2 s took 3.6 s.
                Map.entry("KAFKA_BROKER_SESSION_TIMEOUT_MS", "2000"),
                Map.entry("KAFKA_HEAP_OPTS", "-Xms512m -Xmx512m"));
    }
}
