package ledgerline.harness.topology;

/**
 * One Toxiproxy proxy per network link. Every client reaches its server only through its own proxy,
 * so a fault on one link never touches another. {@code checker_pg} and {@code host_kafka} serve the
 * harness itself and never get faults.
 */
public enum Link {
    CLIENT_API("client_api", 8666, "api:8080", true),
    API_PG("api_pg", 8667, "postgres:5432", true),
    RELAY_PG("relay_pg", 8668, "postgres:5432", true),
    CONSUMER_PG("consumer_pg", 8669, "postgres:5432", true),
    RELAY_KAFKA("relay_kafka", 8670, "kafka:" + KafkaListeners.RELAY_PORT, true),
    CONSUMER_KAFKA("consumer_kafka", 8671, "kafka:" + KafkaListeners.CONSUMER_PORT, true),
    CHECKER_PG("checker_pg", 8672, "postgres:5432", false),
    HOST_KAFKA("host_kafka", 8673, "kafka:" + KafkaListeners.HOST_PORT, false);

    private final String proxyName;
    private final int listenPort;
    private final String upstream;
    private final boolean faultable;

    Link(String proxyName, int listenPort, String upstream, boolean faultable) {
        this.proxyName = proxyName;
        this.listenPort = listenPort;
        this.upstream = upstream;
        this.faultable = faultable;
    }

    public String proxyName() {
        return proxyName;
    }

    /** The port Toxiproxy listens on inside the network; also the container port the host maps. */
    public int listenPort() {
        return listenPort;
    }

    public String upstream() {
        return upstream;
    }

    public boolean faultable() {
        return faultable;
    }

    /** The address containers on the harness network use for this link. */
    public String inNetworkAddress() {
        return "toxiproxy:" + listenPort;
    }
}
