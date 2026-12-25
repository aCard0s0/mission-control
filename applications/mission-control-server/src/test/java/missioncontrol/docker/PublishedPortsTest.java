package missioncontrol.docker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import missioncontrol.framework.DockerHostRef;
import org.junit.jupiter.api.Test;

/** The live read a webhook route's {@code published} flag comes from. */
class PublishedPortsTest {

  private static final DockerHostRef HOST = new DockerHostRef("dh-local", "unix:///sock");

  private final DockerClients clients = mock(DockerClients.class, RETURNS_DEEP_STUBS);
  private final PublishedPorts subject = new PublishedPorts(clients);

  private void hostConfig(HostConfig config) {
    when(clients.forUrl(HOST.url()).inspectContainerCmd("c1").exec().getHostConfig())
        .thenReturn(config);
  }

  @Test
  void onlyAPortWithAHostBindingCountsAsPublished() {
    Ports ports = new Ports();
    ports.bind(ExposedPort.tcp(8644), Ports.Binding.bindPort(18644));
    ports.getBindings().put(ExposedPort.tcp(9000), new Ports.Binding[0]);   // exposed, not bound
    ports.getBindings().put(ExposedPort.tcp(9001), null);
    hostConfig(new HostConfig().withPortBindings(ports));

    assertThat(subject.of(HOST, "c1")).containsExactly(8644);
  }

  @Test
  void aContainerWithNoHostConfigOrNoBindingsPublishesNothing() {
    hostConfig(null);
    assertThat(subject.of(HOST, "c1")).isEmpty();

    HostConfig bare = mock(HostConfig.class);
    when(bare.getPortBindings()).thenReturn(null);
    hostConfig(bare);
    assertThat(subject.of(HOST, "c1")).isEmpty();
  }
}
