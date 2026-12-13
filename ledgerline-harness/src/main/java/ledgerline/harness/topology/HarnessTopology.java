package ledgerline.harness.topology;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.sql.DataSource;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The full topology of one harness run: Toxiproxy, Postgres, Kafka and the three app roles on one
 * Docker network, with a proxy on every link. Every host port is published on 127.0.0.1 only, and host
 * code connects to that address. Host code reads only Toxiproxy's mapped ports, which
 * never change because Toxiproxy is never killed or paused; the relay and consumer health ports are
 * read from Docker after every start, because a kill and start remaps them.
 */
public final class HarnessTopology implements AutoCloseable {

    public static final String TOPIC = "ledger.transfer-posted.v1";
    public static final String GROUP = "ledgerline-downstream";
    public static final String API_KEY = "harness-api-key";
    public static final String TOXIPROXY_IMAGE = "ghcr.io/shopify/toxiproxy:2.13.0";
    public static final String POSTGRES_IMAGE = "postgres:18.7";
    public static final String KAFKA_IMAGE = "apache/kafka:4.4.0";
    /**
     * Never "localhost" and never a wildcard publish: Docker publishes on 0.0.0.0 even when another
     * process already holds that port on 127.0.0.1, and a client then reaches that process instead.
     */
    static final String LOOPBACK = "127.0.0.1";

    private static final Map<String, String> PASSWORDS = Map.of(
            "OWNER", "harness-owner", "APP", "harness-app", "RELAY", "harness-relay",
            "CONSUMER", "harness-consumer", "CHECKER", "harness-checker");
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Duration DRAIN_REPORT = Duration.ofSeconds(15);
    private static final Duration DRAIN_POLL = Duration.ofSeconds(1);
    /** Matches max.poll.interval.ms: a killed consumer's restart and session timeout can hold lag still longer than 30 s. */
    public static final Duration DRAIN_STALL = Duration.ofSeconds(60);
    public static final Duration DRAIN_CAP = Duration.ofMinutes(10);

    private final Network network = Network.newNetwork();
    private final DockerClient docker = DockerClientFactory.instance().client();
    private final ToxiproxyContainer toxiproxy;
    private final PostgreSQLContainer postgres;
    private final Map<Target, GenericContainer<?>> apps = new EnumMap<>(Target.class);
    private final Map<Link, Proxy> proxies = new EnumMap<>(Link.class);
    private GenericContainer<?> kafka;

    private HarnessTopology() {
        toxiproxy = onLoopback(new ToxiproxyContainer(TOXIPROXY_IMAGE))
                .withNetwork(network).withNetworkAliases("toxiproxy");
        postgres = onLoopback(new PostgreSQLContainer(POSTGRES_IMAGE))
                .withNetwork(network)
                .withNetworkAliases("postgres")
                .withDatabaseName("ledgerline")
                .withEnv(passwordEnv());
    }

    /**
     * Starts everything in the order 5.6 needs: Toxiproxy first (its mapped ports go into Kafka's
     * advertised listeners), then Postgres and Kafka, then the api (which migrates), relay and consumer.
     *
     * @param appImage   the app image, built or tagged elsewhere
     * @param rolesSql   the repository's deploy/postgres/initdb/01-roles.sql
     * @param appEnv     extra environment per role, for example a mutation switch
     */
    public static HarnessTopology start(Future<String> appImage, Path rolesSql, Map<Target, Map<String, String>> appEnv) {
        HarnessTopology t = new HarnessTopology();
        try {
            t.toxiproxy.start();
            t.createProxies();
            t.postgres.withCopyFileToContainer(MountableFile.forHostPath(rolesSql),
                    "/docker-entrypoint-initdb.d/01-roles.sql");
            t.postgres.start();
            t.startKafka();
            for (Target role : new Target[] {Target.API, Target.RELAY, Target.CONSUMER}) {
                t.startApp(role, appImage, appEnv.getOrDefault(role, Map.of()));
            }
            return t;
        } catch (RuntimeException e) {
            t.close();
            throw e;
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

    private void createProxies() {
        ToxiproxyClient client = new ToxiproxyClient(LOOPBACK, toxiproxy.getControlPort());
        for (Link link : Link.values()) {
            try {
                proxies.put(link, client.createProxy(link.proxyName(), "0.0.0.0:" + link.listenPort(), link.upstream()));
            } catch (IOException e) {
                throw new IllegalStateException("could not create proxy " + link.proxyName(), e);
            }
        }
    }

    private void startKafka() {
        kafka = onLoopback(new GenericContainer<>(KAFKA_IMAGE))
                .withNetwork(network)
                .withNetworkAliases("kafka")
                .withEnv(KafkaListeners.brokerEnv(mappedPort(Link.HOST_KAFKA)))
                .waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(READY_TIMEOUT));
        kafka.start();
    }

    private void startApp(Target role, Future<String> image, Map<String, String> extraEnv) {
        Map<String, String> env = new HashMap<>(passwordEnv());
        env.put("LEDGERLINE_ROLE", role.alias());
        env.put("LEDGERLINE_DB_HOST", "toxiproxy");
        env.put("LEDGERLINE_DB_PORT", Integer.toString(databaseLink(role).listenPort()));
        env.put("LEDGERLINE_API_KEY", API_KEY);
        if (role == Target.RELAY) {
            env.put("LEDGERLINE_KAFKA_BOOTSTRAP", Link.RELAY_KAFKA.inNetworkAddress());
        } else if (role == Target.CONSUMER) {
            env.put("LEDGERLINE_KAFKA_BOOTSTRAP", Link.CONSUMER_KAFKA.inNetworkAddress());
        }
        // Three JVMs share the Docker VM with Kafka and Postgres; cap each heap.
        env.put("JAVA_TOOL_OPTIONS", "-Xmx384m");
        env.putAll(extraEnv);
        GenericContainer<?> app = onLoopback(new GenericContainer<>(image))
                .withNetwork(network)
                .withNetworkAliases(role.alias())
                .withEnv(env)
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200).withStartupTimeout(READY_TIMEOUT));
        app.start();
        apps.put(role, app);
    }

    private static Link databaseLink(Target role) {
        return switch (role) {
            case API -> Link.API_PG;
            case RELAY -> Link.RELAY_PG;
            case CONSUMER -> Link.CONSUMER_PG;
            case POSTGRES -> throw new IllegalArgumentException("postgres has no database link");
        };
    }

    // ---- process faults -------------------------------------------------------------------------

    /** SIGKILL. The container stays, so its data and network alias stay. */
    public void kill(Target target) {
        docker.killContainerCmd(containerId(target)).withSignal("KILL").exec();
    }

    /** Starts a killed or stopped container and waits until a real call through its path answers. */
    public void startAgain(Target target) {
        startContainer(target);
        awaitReady(target);
    }

    /**
     * Waits for a real ready call, starting the container again whenever it has exited meanwhile.
     * The api refuses to start without its database, so an api restarted while its database link is
     * down exits at boot; this keeps restarting it until the link is back.
     */
    public void startAgainRestartingIfExited(Target target) {
        startContainer(target);
        awaitReadyRestartingIfExited(target);
    }

    public void awaitReadyRestartingIfExited(Target target) {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (ready(target)) {
                return;
            }
            if (!isRunning(target)) {
                sleep(Duration.ofSeconds(1));
                startContainer(target);
            }
            sleep(POLL);
        }
        throw new IllegalStateException(target.alias() + " not ready within " + READY_TIMEOUT);
    }

    /**
     * docker start. A container that is already running counts as started: heal and a kill's end can
     * both start the same container, and Docker answers the second with 304 Not Modified.
     */
    private void startContainer(Target target) {
        try {
            docker.startContainerCmd(containerId(target)).exec();
        } catch (NotModifiedException alreadyStarted) {
            // Someone else started it first; the caller waits for ready either way.
        }
    }

    public void pause(Target target) {
        docker.pauseContainerCmd(containerId(target)).exec();
    }

    public void unpause(Target target) {
        docker.unpauseContainerCmd(containerId(target)).exec();
    }

    /** Graceful stop, for tests that need the container down without a crash. */
    public void stop(Target target) {
        docker.stopContainerCmd(containerId(target)).withTimeout(10).exec();
    }

    /** True while the container's process runs, paused or not. False after a kill or stop. */
    public boolean isRunning(Target target) {
        return Boolean.TRUE.equals(docker.inspectContainerCmd(containerId(target)).exec().getState().getRunning());
    }

    public boolean isPaused(Target target) {
        return Boolean.TRUE.equals(docker.inspectContainerCmd(containerId(target)).exec().getState().getPaused());
    }

    /** The container's current address on the harness network. */
    public String networkIp(Target target) {
        Map<String, ContainerNetwork> networks = docker.inspectContainerCmd(containerId(target)).exec()
                .getNetworkSettings().getNetworks();
        return networks.values().stream()
                .filter(n -> network.getId().equals(n.getNetworkID()))
                .map(ContainerNetwork::getIpAddress)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(target + " is not on the harness network"));
    }

    public String containerId(Target target) {
        return target == Target.POSTGRES ? postgres.getContainerId() : apps.get(target).getContainerId();
    }

    /** The image id (sha256 digest of the image config) a container runs, by its name in {@link #containerIds()}. */
    public String imageId(String containerName) {
        String id = containerIds().get(containerName);
        if (id == null) {
            throw new IllegalArgumentException("no container " + containerName);
        }
        return docker.inspectContainerCmd(id).exec().getImageId();
    }

    /** An app role's /actuator/info body, such as its active mutation switches. */
    public String info(Target target) {
        return actuator(target, "/actuator/info");
    }

    /** Every container of the run by name, for memory sampling and image digests. */
    public Map<String, String> containerIds() {
        Map<String, String> ids = new LinkedHashMap<>();
        ids.put("toxiproxy", toxiproxy.getContainerId());
        ids.put("postgres", postgres.getContainerId());
        ids.put("kafka", kafka.getContainerId());
        apps.forEach((role, app) -> ids.put(role.alias(), app.getContainerId()));
        return ids;
    }

    public Network network() {
        return network;
    }

    /** Waits for a real call: SQL for Postgres, the health endpoint for an app role. */
    public void awaitReady(Target target) {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (ready(target)) {
                return;
            }
            sleep(POLL);
        }
        throw new IllegalStateException(target.alias() + " not ready within " + READY_TIMEOUT);
    }

    private boolean ready(Target target) {
        try {
            if (target == Target.POSTGRES) {
                return count("SELECT 1") == 1;
            }
            int port = target == Target.API ? mappedPort(Link.CLIENT_API) : currentHealthPort(target);
            return healthy(port);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean healthy(int port) {
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create("http://" + LOOPBACK + ":" + port + "/actuator/health"))
                            .timeout(Duration.ofSeconds(2)).build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The host port for an app's 8080 right now; it changes on every start. */
    private int currentHealthPort(Target target) {
        Ports.Binding[] bindings = docker.inspectContainerCmd(containerId(target)).exec()
                .getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(8080));
        if (bindings == null || bindings.length == 0) {
            throw new IllegalStateException("no port binding yet");
        }
        return Integer.parseInt(bindings[0].getHostPortSpec());
    }

    // ---- links ----------------------------------------------------------------------------------

    /** The proxy for a link, for adding and removing toxics. */
    public Proxy proxy(Link link) {
        return proxies.get(link);
    }

    /** The host port that reaches a link's proxy. Stable for the whole run. */
    public int mappedPort(Link link) {
        return toxiproxy.getMappedPort(link.listenPort());
    }

    /** The api base URI for the workload client, through {@code client_api}. */
    public URI apiUri() {
        return URI.create("http://" + LOOPBACK + ":" + mappedPort(Link.CLIENT_API));
    }

    /** The checker's read-only view of both schemas, through {@code checker_pg}. */
    public DataSource checkerDataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://" + LOOPBACK + ":" + mappedPort(Link.CHECKER_PG) + "/ledgerline");
        ds.setUser("ledgerline_checker");
        ds.setPassword(PASSWORDS.get("CHECKER"));
        return ds;
    }

    public String hostKafkaBootstrap() {
        return LOOPBACK + ":" + mappedPort(Link.HOST_KAFKA);
    }

    // ---- drain ----------------------------------------------------------------------------------

    public long count(String sql) {
        try (Connection c = checkerDataSource().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("query failed: " + sql, e);
        }
    }

    public long unpublished() {
        return count("SELECT count(*) FROM ledger.outbox WHERE published_at IS NULL");
    }

    /** End offset minus the group's committed offset, summed over the topic's partitions. */
    public long consumerLag() {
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading consumer lag", e);
        } catch (Exception e) {
            throw new IllegalStateException("could not read consumer lag", e);
        }
    }

    /**
     * Drained means outbox unpublished, consumer lag and client in-flight are all 0 at once. Returns
     * false if that does not happen within the timeout; transient read errors count as not drained.
     */
    public boolean drain(LongSupplier clientInFlight, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (drainedNow(clientInFlight, this::unpublished, this::consumerLag)) {
                    return true;
                }
            } catch (RuntimeException e) {
                // A read during recovery can fail; that is "not drained yet".
            }
            sleep(Duration.ofMillis(250));
        }
        return false;
    }

    /**
     * The harness run's drain: done when in-flight, unpublished and lag are all 0 in one poll; over as
     * stalled after 60 s without a new low of their sum, or at a 10 minute cap. Polls every second and
     * reports where it stands every 15 s and when it gives up, so a slow drain is told from a stuck one.
     *
     * @throws IllegalStateException if it gives up with no complete reading in the last 60 s, naming the
     *                               last read error: that is a harness defect, not a drain timeout
     */
    public boolean drainUntilQuiet(LongSupplier clientInFlight, Consumer<String> progress) {
        return drainUntilQuiet(clientInFlight, this::unpublished, this::consumerLag, System::nanoTime,
                () -> sleep(DRAIN_POLL), progress);
    }

    static boolean drainUntilQuiet(LongSupplier clientInFlight, LongSupplier unpublished, LongSupplier lag,
                                   LongSupplier nanoClock, Runnable pause, Consumer<String> progress) {
        long started = nanoClock.getAsLong();
        DrainWatch watch = new DrainWatch(DRAIN_STALL, DRAIN_CAP, started);
        long nextReport = started + DRAIN_REPORT.toNanos();
        AtomicReference<RuntimeException> lastError = new AtomicReference<>();
        Supplier<String> standing = () -> "after " + (nanoClock.getAsLong() - started) / 1_000_000_000
                + " s: client in flight " + clientInFlight.getAsLong() + ", outbox unpublished "
                + readOrError(unpublished) + ", consumer lag " + readOrError(lag);
        while (true) {
            DrainWatch.State state = watch.observe(clientInFlight.getAsLong(), readOrNull(unpublished, lastError),
                    readOrNull(lag, lastError), nanoClock.getAsLong());
            switch (state) {
                case DRAINED -> {
                    return true;
                }
                case STALLED, CAPPED -> {
                    progress.accept("gave up, " + (state == DrainWatch.State.STALLED
                            ? "no new low for " + DRAIN_STALL.toSeconds() + " s"
                            : "cap of " + DRAIN_CAP.toMinutes() + " min reached") + ": " + standing.get());
                    return false;
                }
                case UNREADABLE -> {
                    RuntimeException cause = lastError.get();
                    throw new IllegalStateException("could not read the backlog for " + DRAIN_STALL.toSeconds()
                            + " s, last error: " + (cause == null ? "none" : cause.getMessage()), cause);
                }
                case DRAINING -> {
                    if (nanoClock.getAsLong() >= nextReport) {
                        progress.accept(standing.get());
                        nextReport += DRAIN_REPORT.toNanos();
                    }
                    pause.run();
                }
            }
        }
    }

    private static Long readOrNull(LongSupplier read, AtomicReference<RuntimeException> lastError) {
        try {
            return read.getAsLong();
        } catch (RuntimeException e) {
            lastError.set(e);
            return null;
        }
    }

    private static String readOrError(LongSupplier read) {
        try {
            return Long.toString(read.getAsLong());
        } catch (RuntimeException e) {
            return "unreadable (" + e.getClass().getSimpleName() + ")";
        }
    }

    /**
     * One drain check. The three legs are read in order and stop at the first non-zero one, so
     * while the client still has requests in flight the database and Kafka are not asked.
     */
    static boolean drainedNow(LongSupplier clientInFlight, LongSupplier unpublished, LongSupplier lag) {
        return clientInFlight.getAsLong() == 0 && unpublished.getAsLong() == 0 && lag.getAsLong() == 0;
    }

    /**
     * A value from an app role's /actuator/prometheus, such as a counter, read through the health
     * port Docker gives the container now. Empty when the metric is not exported.
     */
    public OptionalDouble metric(Target target, String name) {
        if (target == Target.POSTGRES) {
            throw new IllegalArgumentException("postgres exports no metrics");
        }
        return actuator(target, "/actuator/prometheus").lines()
                .filter(line -> line.startsWith(name + " ") || line.startsWith(name + "{"))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                .findFirst();
    }

    private String actuator(Target target, String path) {
        int port = target == Target.API ? mappedPort(Link.CLIENT_API) : currentHealthPort(target);
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://" + LOOPBACK + ":" + port + path))
                            .timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + path + " of " + target.alias(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading " + path, e);
        }
    }

    public Admin admin() {
        return Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, hostKafkaBootstrap(),
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 10000,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15000));
    }

    /** The logs of an app container so far, for tests that look for a code path. */
    public String logs(Target target) {
        return target == Target.POSTGRES ? postgres.getLogs() : apps.get(target).getLogs();
    }

    @Override
    public void close() {
        apps.values().forEach(GenericContainer::stop);
        if (kafka != null) {
            kafka.stop();
        }
        postgres.stop();
        toxiproxy.stop();
        network.close();
    }

    private static Map<String, String> passwordEnv() {
        Map<String, String> env = new HashMap<>();
        PASSWORDS.forEach((role, password) -> env.put("LEDGERLINE_" + role + "_PASSWORD", password));
        return env;
    }

    static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
