package ledgerline.it.support;

import org.testcontainers.core.CreateContainerCmdModifier;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;

/**
 * Publishes the exposed ports of every container this module's tests start, Ryuk included, on
 * 127.0.0.1 only. Docker on macOS publishes on every address even when another process already holds
 * the port on 127.0.0.1, and a client then reaches that process; bound to loopback, the start fails
 * instead. Testcontainers finds this class through META-INF/services.
 */
public final class LoopbackPorts implements CreateContainerCmdModifier {

    @Override
    public CreateContainerCmd modify(CreateContainerCmd create) {
        Ports bindings = new Ports();
        ExposedPort[] exposed = create.getExposedPorts();
        for (ExposedPort port : exposed == null ? new ExposedPort[0] : exposed) {
            bindings.bind(port, Ports.Binding.bindIp("127.0.0.1"));
        }
        create.getHostConfig().withPortBindings(bindings).withPublishAllPorts(false);
        return create;
    }
}
