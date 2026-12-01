package ledgerline.relay;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.errors.TopicExistsException;

/** The topic every TransferPosted event goes to. Broker auto-create is off, so the relay creates it. */
public final class TransferPostedTopic {

    public static final String NAME = "ledger.transfer-posted.v1";
    public static final int PARTITIONS = 3;
    public static final short REPLICATION_FACTOR = 1;

    private static final Duration ADMIN_TIMEOUT = Duration.ofSeconds(10);

    private TransferPostedTopic() {
    }

    /** Creates the topic if it is missing. Throws on any other failure, so the caller can back off and retry. */
    public static void ensureExists(String bootstrap) throws InterruptedException {
        Map<String, Object> config = Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) ADMIN_TIMEOUT.toMillis(),
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) ADMIN_TIMEOUT.toMillis());
        try (Admin admin = Admin.create(config)) {
            admin.createTopics(List.of(new NewTopic(NAME, PARTITIONS, REPLICATION_FACTOR)))
                    .all()
                    .get(ADMIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw new IllegalStateException("Could not create topic " + NAME, e.getCause());
            }
        } catch (TimeoutException e) {
            throw new IllegalStateException("Timed out creating topic " + NAME, e);
        }
    }
}
