package missioncontrol.agents;

import missioncontrol.agents.api.AgentSetupDto;
import missioncontrol.agents.api.EnvEntry;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentSetup;
import missioncontrol.framework.DockerHostRef;
import java.util.List;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** AgentSetup for whichever framework runs in the container a call names — see {@link RoutedProfiles}. */
@Primary
@Component
public class RoutedSetup implements AgentSetup {

  private final Frameworks frameworks;

  RoutedSetup(Frameworks frameworks) {
    this.frameworks = frameworks;
  }

  private AgentSetup target(DockerHostRef host, String containerId) {
    AgentFramework framework = frameworks.of(host, containerId);
    AgentSetup target = framework.setup();
    if (target == null) {
      throw new UnsupportedOperationException(framework.label() + " agents have no credential setup");
    }
    return target;
  }

  @Override
  public AgentSetupDto setup(DockerHostRef host, String containerId, String name) {
    return target(host, containerId).setup(host, containerId, name);
  }

  @Override
  public AgentSetupDto putEnv(DockerHostRef host, String containerId, String name, List<EnvEntry> entries) {
    return target(host, containerId).putEnv(host, containerId, name, entries);
  }

  @Override
  public AgentSetupDto initEnv(DockerHostRef host, String containerId, String name) {
    return target(host, containerId).initEnv(host, containerId, name);
  }
}
