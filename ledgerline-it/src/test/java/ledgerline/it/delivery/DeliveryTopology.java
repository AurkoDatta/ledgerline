package ledgerline.it.delivery;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import javax.sql.DataSource;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One fresh delivery topology: the relay and the consumer as real containers built from the app's exec
 * jar, each on two Docker networks, one shared with Postgres and one shared with Kafka. The api runs in
 * the test JVM. Kafka uses the stock container with an extra in-network listener; it is never killed
 * or moved in these tests, so its mapped port stays valid. Cutting an app off Kafka takes the app off
 * the Kafka network and leaves the broker alone: on a Linux Docker engine a container that leaves and
 * rejoins its network gets a new host port, which Kafka's advertised host listener would not follow.
 * Relay and consumer are killed with SIGKILL and started again, so their host ports are read from
 * Docker after every start, never from Testcontainers' cache. Every host port is published on
 * 127.0.0.1 only, and host code connects to that address.
 */
final class DeliveryTopology implements AutoCloseable {

    static final String TOPIC = "ledger.transfer-posted.v1";
    static final String GROUP = "ledgerline-downstream";
    static final String API_KEY = "delivery-test-key";
    static final Duration READY_TIMEOUT = Duration.ofSeconds(90);
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(120);

    /**
     * Never "localhost" and never a wildcard publish: Docker publishes on 0.0.0.0 even when another
     * process already holds that port on 127.0.0.1, and a client then reaches that process instead.
     */
    private static final String LOOPBACK = "127.0.0.1";
    private static final String KAFKA_INTERNAL = "kafka:19092";
    private static final Path ROLES = Path.of("..", "deploy", "postgres", "initdb", "01-roles.sql");
    private static final Path APP_JAR = Path.of("target", "app", "ledgerline.jar");
    private static final Map<String, String> PASSWORDS = Map.of(
            "ledgerline_owner", "owner-test", "ledgerline_app", "app-test", "ledgerline_relay", "relay-test",
            "ledgerline_consumer", "consumer-test", "ledgerline_checker", "checker-test");

    /** Built once per test JVM from the jar that maven-dependency-plugin copies in pre-integration-test. */
    private static final ImageFromDockerfile APP_IMAGE = new ImageFromDockerfile("ledgerline-it-app", false)
            .withFileFromPath("ledgerline.jar", requireJar())
            .withDockerfileFromBuilder(b -> b
                    .from("eclipse-temurin:21.0.13.1_2-jre-noble")
                    .copy("ledgerline.jar", "/app/ledgerline.jar")
                    .entryPoint("java", "-XX:MaxRAMPercentage=75", "-jar", "/app/ledgerline.jar")
                    .build());

    private final Network network = Network.newNetwork();
    private final Network kafkaNetwork = Network.newNetwork();
    private final PostgreSQLContainer postgres;
    private final KafkaContainer kafka;
    private final Map<String, GenericContainer<?>> apps = new LinkedHashMap<>();
    private final DockerClient docker = DockerClientFactory.instance().client();

    private DeliveryTopology() {
        postgres = onLoopback(new PostgreSQLContainer("postgres:18.7") {
                    @Override
                    public String getHost() {
                        return LOOPBACK;
                    }
                })
                .withNetwork(network)
                .withNetworkAliases("postgres")
                .withDatabaseName("ledgerline")
                .withCopyFileToContainer(MountableFile.forHostPath(ROLES), "/docker-entrypoint-initdb.d/01-roles.sql")
                .withEnv(passwordEnv());
        // getHost() also names the advertised host listener, so clients that follow metadata stay on 127.0.0.1.
        kafka = onLoopback(new KafkaContainer("apache/kafka:4.4.0") {
                    @Override
                    public String getHost() {
                        return LOOPBACK;
                    }
                })
                .withNetwork(kafkaNetwork)
                .withNetworkAliases("kafka")
                .withListener(KAFKA_INTERNAL)
                .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
    }

    /** Starts Postgres and Kafka, applies the migrations, then starts the relay and the consumer. */
    static DeliveryTopology start() {
        DeliveryTopology topology = new DeliveryTopology();
        topology.postgres.start();
        topology.kafka.start();
        topology.migrate();
        topology.startApp("relay", "relay", Map.of());
        topology.startApp("consumer", "consumer", Map.of());
        return topology;
    }

    /**
     * Starts an app container in a role under a name. Extra environment variables go on top, for
     * example the mutation profile and switch for a second consumer.
     */
    void startApp(String name, String role, Map<String, String> extraEnv) {
        Map<String, String> env = new HashMap<>(passwordEnv());
        env.put("LEDGERLINE_ROLE", role);
        env.put("LEDGERLINE_DB_HOST", "postgres");
        env.put("LEDGERLINE_KAFKA_BOOTSTRAP", KAFKA_INTERNAL);
        env.putAll(extraEnv);
        GenericContainer<?> app = onLoopback(new AppContainer(this::joinKafkaNetwork))
                .withNetwork(network)
                .withEnv(env)
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200)
                        .withStartupTimeout(READY_TIMEOUT));
        app.start();
        apps.put(name, app);
    }

    /** An app role container, reached on 127.0.0.1, put on the Kafka network before it starts. */
    private static final class AppContainer extends GenericContainer<AppContainer> {
        private final Consumer<String> created;

        AppContainer(Consumer<String> created) {
            super(APP_IMAGE);
            this.created = created;
        }

        @Override
        protected void containerIsCreated(String containerId) {
            created.accept(containerId);
        }

        @Override
        public String getHost() {
            return LOOPBACK;
        }
    }

    /** Publishes the container's exposed ports on the loopback address only. A port already held fails the start. */
    private static <C extends GenericContainer<?>> C onLoopback(C container) {
        container.withCreateContainerCmdModifier(create -> {
            Ports bindings = new Ports();
            ExposedPort[] exposed = create.getExposedPorts();
            for (ExposedPort port : exposed == null ? new ExposedPort[0] : exposed) {
                bindings.bind(port, Ports.Binding.bindIp(LOOPBACK));
            }
            create.getHostConfig().withPortBindings(bindings).withPublishAllPorts(false);
        });
        return container;
    }

    /** SIGKILL, then start the same container again and wait for a real health call to answer. */
    void killAndRestart(String name) {
        kill(name);
        startStoppedApp(name);
    }

    /** SIGKILL only; the container stays, so {@link #startStoppedApp} can start it again. */
    void kill(String name) {
        docker.killContainerCmd(apps.get(name).getContainerId()).withSignal("KILL").exec();
    }

    /** Freezes every process in the container (docker pause); a later SIGKILL ends it where it stopped. */
    void pause(String name) {
        docker.pauseContainerCmd(apps.get(name).getContainerId()).exec();
    }

    /** Thaws a container frozen with {@link #pause}. */
    void unpause(String name) {
        docker.unpauseContainerCmd(apps.get(name).getContainerId()).exec();
    }

    /**
     * Takes an app off the Kafka network; it keeps Postgres. What it sends to Kafka from then on is
     * lost on the wire, so an app killed before {@link #reconnectToKafka} never reaches the broker.
     */
    void cutFromKafka(String name) {
        docker.disconnectFromNetworkCmd().withNetworkId(kafkaNetwork.getId())
                .withContainerId(apps.get(name).getContainerId()).withForce(true).exec();
    }

    /** Puts an app, running or stopped, back on the Kafka network. */
    void reconnectToKafka(String name) {
        joinKafkaNetwork(apps.get(name).getContainerId());
    }

    private void joinKafkaNetwork(String containerId) {
        docker.connectToNetworkCmd().withNetworkId(kafkaNetwork.getId()).withContainerId(containerId).exec();
    }

    /** Waits until a container killed with {@link #kill} has exited, so none of its packets are still in flight. */
    void awaitExited(String name) {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (Boolean.TRUE.equals(docker.inspectContainerCmd(apps.get(name).getContainerId()).exec()
                .getState().getRunning())) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(name + " still running " + READY_TIMEOUT + " after SIGKILL");
            }
            sleep(Duration.ofMillis(50));
        }
    }

    /** A counter or gauge from an app's /actuator/prometheus, summed over its label sets; 0 when absent. */
    double metric(String name, String metric) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI uri = URI.create("http://" + LOOPBACK + ":" + currentHostPort(name) + "/actuator/prometheus");
        try {
            String body = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            return body.lines()
                    .filter(line -> line.startsWith(metric + " ") || line.startsWith(metric + "{"))
                    .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                    .sum();
        } catch (Exception e) {
            throw new IllegalStateException("could not read " + metric + " from " + name, e);
        }
    }

    /** A graceful stop that keeps the container, so it can be started again. */
    void stopApp(String name) {
        docker.stopContainerCmd(apps.get(name).getContainerId()).withTimeout(10).exec();
    }

    void startStoppedApp(String name) {
        docker.startContainerCmd(apps.get(name).getContainerId()).exec();
        awaitHealthy(name);
    }

    private void awaitHealthy(String name) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                URI health = URI.create("http://" + LOOPBACK + ":" + currentHostPort(name) + "/actuator/health");
                HttpResponse<String> response = http.send(
                        HttpRequest.newBuilder(health).timeout(Duration.ofSeconds(2)).build(),
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (Exception e) {
                // Not ready yet: connection refused, no port binding yet, or a timeout.
            }
            sleep(Duration.ofMillis(200));
        }
        throw new AssertionError(name + " did not become healthy within " + READY_TIMEOUT);
    }

    /** The host port Docker gives 8080 right now; it changes on every start. */
    private int currentHostPort(String name) {
        Ports.Binding[] bindings = docker.inspectContainerCmd(apps.get(name).getContainerId()).exec()
                .getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(8080));
        if (bindings == null || bindings.length == 0) {
            throw new IllegalStateException("no port binding yet");
        }
        return Integer.parseInt(bindings[0].getHostPortSpec());
    }

    private void migrate() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), "ledgerline_owner", PASSWORDS.get("ledgerline_owner"))
                .defaultSchema("flyway")
                .schemas("flyway")
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    /** Properties for the in-process api role against this topology's Postgres. */
    Map<String, Object> apiProperties() {
        return Map.of(
                "spring.datasource.url", postgres.getJdbcUrl(),
                "spring.datasource.password", PASSWORDS.get("ledgerline_app"),
                "spring.flyway.password", PASSWORDS.get("ledgerline_owner"),
                "ledgerline.api-key", API_KEY,
                "server.port", 0);
    }

    DataSource checkerDataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(postgres.getJdbcUrl());
        ds.setUser("ledgerline_checker");
        ds.setPassword(PASSWORDS.get("ledgerline_checker"));
        return ds;
    }

    String kafkaBootstrap() {
        return kafka.getBootstrapServers();
    }

    long count(String sql) {
        try (Connection c = checkerDataSource().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("query failed: " + sql, e);
        }
    }

    long unpublished() {
        return count("SELECT count(*) FROM ledger.outbox WHERE published_at IS NULL");
    }

    long published() {
        return count("SELECT count(*) FROM ledger.outbox WHERE published_at IS NOT NULL");
    }

    long inboxRows() {
        return count("SELECT count(*) FROM downstream.inbox");
    }

    /** Sum over the topic's partitions of end offset minus the group's committed offset. */
    long consumerLag() {
        try (Admin admin = admin()) {
            Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets(GROUP)
                    .partitionsToOffsetAndMetadata().get();
            Set<TopicPartition> partitions = admin.describeTopics(Set.of(TOPIC)).allTopicNames().get().get(TOPIC)
                    .partitions().stream()
                    .map(p -> new TopicPartition(TOPIC, p.partition()))
                    .collect(Collectors.toSet());
            Map<TopicPartition, ListOffsetsResultInfo> ends = admin.listOffsets(
                    partitions.stream().collect(Collectors.toMap(tp -> tp, tp -> OffsetSpec.latest()))).all().get();
            long lag = 0;
            for (TopicPartition tp : partitions) {
                OffsetAndMetadata offset = committed.get(tp);
                lag += ends.get(tp).offset() - (offset == null ? 0 : offset.offset());
            }
            return lag;
        } catch (Exception e) {
            throw new IllegalStateException("could not read consumer lag", e);
        }
    }

    /** Sum over the topic's partitions of the group's committed offsets. */
    long committedOffsets() {
        try (Admin admin = admin()) {
            return admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get().values().stream()
                    .mapToLong(OffsetAndMetadata::offset)
                    .sum();
        } catch (Exception e) {
            throw new IllegalStateException("could not read the committed offsets", e);
        }
    }

    /** Points the group at the start of every partition. Only works while no member is in the group. */
    void resetGroupToEarliest() {
        try (Admin admin = admin()) {
            Set<TopicPartition> partitions = admin.describeTopics(Set.of(TOPIC)).allTopicNames().get().get(TOPIC)
                    .partitions().stream()
                    .map(p -> new TopicPartition(TOPIC, p.partition()))
                    .collect(Collectors.toSet());
            Map<TopicPartition, ListOffsetsResultInfo> starts = admin.listOffsets(
                    partitions.stream().collect(Collectors.toMap(tp -> tp, tp -> OffsetSpec.earliest()))).all().get();
            Map<TopicPartition, OffsetAndMetadata> reset = starts.entrySet().stream()
                    .collect(Collectors.toMap(Map.Entry::getKey, e -> new OffsetAndMetadata(e.getValue().offset())));
            admin.alterConsumerGroupOffsets(GROUP, reset).all().get();
        } catch (Exception e) {
            throw new IllegalStateException("could not reset the consumer group", e);
        }
    }

    /**
     * Waits until nothing is unpublished and the consumer group has no lag. A read that fails counts as
     * not drained yet, so Kafka or Postgres out of reach for a moment does not end the wait.
     */
    void drain() {
        long deadline = System.nanoTime() + DRAIN_TIMEOUT.toNanos();
        RuntimeException lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                if (unpublished() == 0 && consumerLag() == 0) {
                    return;
                }
                lastError = null;
            } catch (RuntimeException e) {
                lastError = e;
            }
            sleep(Duration.ofMillis(250));
        }
        throw new AssertionError("drain timed out: unpublished " + readOrError(this::unpublished)
                + ", lag " + readOrError(this::consumerLag), lastError);
    }

    private static String readOrError(LongSupplier read) {
        try {
            return Long.toString(read.getAsLong());
        } catch (RuntimeException e) {
            return "unreadable (" + e.getMessage() + ")";
        }
    }

    private Admin admin() {
        return Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 10000,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15000));
    }

    @Override
    public void close() {
        apps.values().forEach(GenericContainer::stop);
        kafka.stop();
        postgres.stop();
        network.close();
        kafkaNetwork.close();
    }

    private static Map<String, String> passwordEnv() {
        Map<String, String> env = new HashMap<>();
        PASSWORDS.forEach((role, password) ->
                env.put("LEDGERLINE_" + role.substring("ledgerline_".length()).toUpperCase(Locale.ROOT) + "_PASSWORD", password));
        return env;
    }

    private static Path requireJar() {
        if (!Files.isRegularFile(APP_JAR)) {
            throw new IllegalStateException(APP_JAR.toAbsolutePath()
                    + " is missing; run the tests through Maven so pre-integration-test copies the app jar");
        }
        return APP_JAR;
    }

    static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
