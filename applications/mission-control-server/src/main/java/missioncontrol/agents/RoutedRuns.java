package missioncontrol.agents;

import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentRuns;
import missioncontrol.framework.DockerHostRef;
import org.springframework.stereotype.Component;

/** The {@link AgentRuns} of whichever framework runs in a container — see {@link RoutedProfiles}. */
@Component
public class RoutedRuns {

  private final Frameworks frameworks;

  RoutedRuns(Frameworks frameworks) {
    this.frameworks = frameworks;
  }

  public AgentRuns of(DockerHostRef host, String containerId) {
    AgentFramework framework = frameworks.of(host, containerId);
    AgentRuns runs = framework.runs();
    if (runs == null) {
      throw new UnsupportedOperationException(framework.label() + " agents have no headless runs here");
    }
    return runs;
  }

  /** @see Frameworks#fullId */
  public String fullId(DockerHostRef host, String containerId) {
    return frameworks.fullId(host, containerId);
  }

  /** @see Frameworks#requireFullId */
  public void requireFullId(DockerHostRef host, String containerId) {
    frameworks.requireFullId(host, containerId);
  }

  /** Whether an agent has a run that has not ended; false where there are none to have. */
  public boolean busy(DockerHostRef host, String containerId, String name) {
    AgentRuns runs = frameworks.of(host, containerId).runs();
    return runs != null && runs.list(host, containerId, name, Integer.MAX_VALUE).stream()
        .anyMatch(run -> !run.status().ended());
  }
}
