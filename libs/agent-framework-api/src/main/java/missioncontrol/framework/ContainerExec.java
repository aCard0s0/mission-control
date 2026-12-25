package missioncontrol.framework;

import java.time.Duration;
import java.util.List;

/**
 * The one way a framework library reaches inside a container: a bounded {@code docker exec}.
 *
 * <p>The server implements this over the Docker Engine API. A library never sees the daemon,
 * which is what keeps it testable against a scripted fake and keeps the server the only thing
 * that holds a Docker client.
 */
public interface ContainerExec {

  record ExecResult(int exitCode, String stdout, String stderr) {}

  /**
   * Stand-in status for an exec the daemon reported no exit code for. Non-zero, so the
   * unchecked callers that use an exit code as a boolean ({@code fileExists},
   * {@code dirExists}) read "no" rather than "yes" when the answer is unknown.
   */
  int EXIT_STATUS_UNAVAILABLE = -1;

  /** Runs a bounded exec as a specific container user; a null or blank user keeps the image's. */
  ExecResult runAsUser(
      DockerHostRef host,
      String containerId,
      String user,
      List<String> command,
      String operation,
      boolean check,
      boolean sensitive,
      Duration timeout);

  /** As above, with {@code stdin} fed to the command, which must read exactly that many bytes. */
  ExecResult runAsUser(
      DockerHostRef host,
      String containerId,
      String user,
      List<String> command,
      String operation,
      boolean check,
      boolean sensitive,
      Duration timeout,
      byte[] stdin);
}
