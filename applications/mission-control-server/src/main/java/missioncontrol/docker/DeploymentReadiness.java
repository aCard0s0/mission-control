package missioncontrol.docker;

import missioncontrol.framework.DockerHostRef;

import com.github.dockerjava.api.DockerClient;
import missioncontrol.framework.UpstreamUnavailableException;
import missioncontrol.framework.AgentFramework;
import java.time.Duration;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * The checks a freshly created agent container must pass before its deploy or upgrade is
 * called a success. What "ready" means is the framework's to say — this runs its check and
 * owns only the verdict.
 *
 * <p>Split out of {@link DockerGateway} because both {@link ContainerDeployer} and
 * {@link ContainerUpgrader} gate their rollback on exactly this verdict — a second copy of
 * these checks would let one path accept a container the other would have rolled back.
 */
@Component
public class DeploymentReadiness {

  private final DockerExecService dockerExec;

  public DeploymentReadiness(DockerExecService dockerExec) {
    this.dockerExec = dockerExec;
  }

  void validate(
      DockerHostRef host, DockerClient client, String containerId, AgentFramework framework,
      List<String> seedProfiles) {
    String label = framework.label();
    requireRunning(client, containerId,
        label + " container exited before readiness checks completed");
    try {
      dockerExec.runAsUser(
          host, containerId, framework.runtime().execUser(),
          framework.readinessCommand(seedProfiles), label + " deployment readiness",
          true, false, Duration.ofSeconds(45));
    } catch (ContainerCommandFailedException notReady) {
      // The framework's check exits non-zero for state it cannot read or a gateway that never
      // reports ready. Both are 503 — the same status the checks two lines above and below
      // report for the same operational outcome — rather than the 400 a rejected command
      // means everywhere else. A gateway that is slow to come up is not a bad request.
      //
      // Only this exception is translated: anything else the exec seam raises already carries
      // its own honest status, and the blanket catch this replaced turned genuine defects
      // into 503 as well.
      throw new UpstreamUnavailableException(
          label + " readiness checks failed: " + notReady.getMessage(), notReady);
    }

    requireRunning(client, containerId, label + " container stopped during readiness checks");
  }

  private static void requireRunning(DockerClient client, String containerId, String message) {
    var state = client.inspectContainerCmd(containerId).exec().getState();
    if (state == null || !Boolean.TRUE.equals(state.getRunning())) {
      throw new UpstreamUnavailableException(message);
    }
  }
}
