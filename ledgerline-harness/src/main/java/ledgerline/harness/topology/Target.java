package ledgerline.harness.topology;

/** The containers process faults (kill, pause) may hit. Kafka and Toxiproxy are never faulted. */
public enum Target {
    POSTGRES("postgres"),
    API("api"),
    RELAY("relay"),
    CONSUMER("consumer");

    private final String alias;

    Target(String alias) {
        this.alias = alias;
    }

    /** The container's network alias, which is also its name in faults.jsonl. */
    public String alias() {
        return alias;
    }
}
