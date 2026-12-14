package ledgerline.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;

/** A port published on every address can be answered by another process on this machine. */
class LoopbackPortsIT {

    @Test
    void everyContainerOfThisRunPublishesOnLoopbackOnly() {
        assertThat(LedgerlinePostgres.jdbcUrl()).startsWith("jdbc:postgresql://127.0.0.1:");
        assertThat(LedgerlineKafka.bootstrapServers()).startsWith("127.0.0.1:");

        List<String> published = new ArrayList<>();
        for (Container container : DockerClientFactory.instance().client().listContainersCmd().exec()) {
            String name = container.getNames()[0];
            // Ryuk, which Testcontainers starts itself, carries the session id in its name instead of a label.
            if (!DockerClientFactory.SESSION_ID.equals(container.getLabels().get("org.testcontainers.sessionId"))
                    && !name.endsWith(DockerClientFactory.SESSION_ID)) {
                continue;
            }
            for (ContainerPort port : container.getPorts()) {
                if (port.getPublicPort() != null) {
                    published.add(name + " " + port.getIp());
                }
            }
        }

        assertThat(published).isNotEmpty().allMatch(port -> port.endsWith(" 127.0.0.1"));
    }
}
