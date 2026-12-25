package missioncontrol.fleet;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import missioncontrol.audit.AuditLog;
import missioncontrol.audit.Audited;
import missioncontrol.docker.DockerExecService;
import missioncontrol.docker.DockerExecService.Captured;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.ResourceConflictException;
import missioncontrol.hosts.HostService;
import missioncontrol.terminal.TerminalProperties;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * One command in an agent container, answered with its output: what the web terminal does, for a
 * caller that is not a person at a keyboard.
 */
@RestController
class ContainerExecController {

  /** Below the ten minutes {@code ApiGateway} waits, so a caller there gets the output so far
   *  rather than a timeout of its own. */
  static final int MAX_TIMEOUT_SECONDS = 540;
  private static final int DEFAULT_TIMEOUT_SECONDS = 60;

  /**
   * @param command an argv, run as it is: no shell reads it unless it names one
   * @param cwd     where to run it; the image's working directory when left out
   */
  record ExecRequest(
      @NotEmpty List<@NotNull String> command,
      String cwd,
      @Size(max = 1_000_000) String stdin,
      @Min(1) @Max(MAX_TIMEOUT_SECONDS) Integer timeoutSeconds) {}

  private final DockerExecService exec;
  private final Frameworks frameworks;
  private final HostService hosts;
  private final TerminalProperties terminal;

  ContainerExecController(DockerExecService exec, Frameworks frameworks, HostService hosts,
      TerminalProperties terminal) {
    this.exec = exec;
    this.frameworks = frameworks;
    this.hosts = hosts;
    this.terminal = terminal;
  }

  @Audited(needsMcpExec = true)
  @PostMapping("/api/containers/{hostId}/{id}/exec")
  Captured exec(@PathVariable String hostId, @PathVariable String id,
      @Valid @RequestBody ExecRequest request) {
    String program = request.command().getFirst();
    if (program.isBlank()) throw new IllegalArgumentException("command[0] must name a program");
    // the first word: a caller that put a whole command line here may have put a token in it
    AuditLog.detail(program.strip().split("\\s", 2)[0]);
    DockerHostRef host = hosts.requireConnected(hostId);
    int seconds = request.timeoutSeconds() == null ? DEFAULT_TIMEOUT_SECONDS : request.timeoutSeconds();
    return exec.capture(host, id, user(host, id), request.command(),
        request.cwd() == null || request.cwd().isBlank() ? null : request.cwd(),
        request.stdin() == null ? null : request.stdin().getBytes(StandardCharsets.UTF_8),
        Duration.ofSeconds(seconds));
  }

  /** The web terminal's user, except that a terminal may be root when the operator set it so. */
  private String user(DockerHostRef host, String containerId) {
    String user = terminal.userFor(frameworks.require(host, containerId));
    String name = user == null ? "" : user.strip().split(":", 2)[0];
    if (name.isEmpty() || name.equals("root") || name.matches("0+")) {
      throw new ResourceConflictException("commands are not run as root from here: MC_TERMINAL_USER "
          + "is root or empty, and this route takes its user from it");
    }
    return user;
  }
}
