package missioncontrol.framework.openclaw;

import missioncontrol.framework.ContainerExec;
import missioncontrol.framework.ContainerExec.ExecResult;
import missioncontrol.framework.ContainerFiles;
import missioncontrol.framework.DockerHostRef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** Every read and write this library makes inside an OpenClaw container. */
@Component
class OpenClawContainer extends ContainerFiles {

  static final String USER = "node";

  /** The CLI is a Node process that takes ~2s to start, so its budget is generous. */
  // measured against 2026.12.18 with the gateway up: a CLI call that writes config goes through
  // the gateway and takes 13-30 s on an idle host, so 60 s failed creates on a merely busy one
  private static final Duration TIMEOUT = Duration.ofSeconds(180);

  OpenClawContainer(ContainerExec exec) {
    super(exec, USER, "OpenClaw command", TIMEOUT);
  }

  /** {@code openclaw <args>}, failing on a non-zero exit. */
  ExecResult cli(DockerHostRef host, String containerId, String... args) {
    List<String> command = new ArrayList<>(List.of("openclaw"));
    command.addAll(List.of(args));
    return run(host, containerId, command);
  }
}
