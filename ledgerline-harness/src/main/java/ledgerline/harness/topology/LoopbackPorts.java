package ledgerline.harness.topology;

import org.testcontainers.core.CreateContainerCmdModifier;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;

/**
 * Publishes the exposed ports of every container the harness starts, Ryuk included, on 127.0.0.1
 * only. A port published on every address can be answered by another process that listens on
 * 127.0.0.1 with the same number; bound to loopback, the start fails instead. Testcontainers finds
 * this class through META-INF/services.
 */
public final class LoopbackPorts implements CreateContainerCmdModifier {

    @Override
    public CreateContainerCmd modify(CreateContainerCmd create) {
        Ports bindings = new Ports();
        ExposedPort[] exposed = create.getExposedPorts();
        for (ExposedPort port : exposed == null ? new ExposedPort[0] : exposed) {
            bindings.bind(port, Ports.Binding.bindIp(HarnessTopology.LOOPBACK));
        }
        create.getHostConfig().withPortBindings(bindings).withPublishAllPorts(false);
        return create;
    }
}
