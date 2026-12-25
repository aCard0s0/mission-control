package missioncontrol.framework;

import missioncontrol.framework.ContainerExec.ExecResult;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Files inside a container, over {@link ContainerExec}: what a framework library that keeps its
 * agents in plain files needs. Paths and values always travel as argv, never interpolated into
 * a script.
 */
public class ContainerFiles {

  /**
   * ponytail: a file body travels as one argv word, which Linux caps at 131071 bytes. Souls,
   * memories and skill files fit; feed it over stdin (as the Hermes library does) when one
   * does not.
   */
  public static final int MAX_BODY_BYTES = 131_071;

  private final ContainerExec exec;
  private final String user;
  private final String operation;
  private final Duration timeout;

  /**
   * @param user      the container user every exec runs as — {@link RuntimeSpec#execUser}
   * @param operation what a failed command is called in an error
   */
  public ContainerFiles(ContainerExec exec, String user, String operation, Duration timeout) {
    this.exec = exec;
    this.user = user;
    this.operation = operation;
    this.timeout = timeout;
  }

  /** Runs a command, failing on a non-zero exit. */
  public ExecResult run(DockerHostRef host, String containerId, List<String> command) {
    return exec.runAsUser(host, containerId, user, command, operation, true, false, timeout);
  }

  /** As {@link #run}, with the argv kept out of errors and logs — it carries a credential. */
  public ExecResult runSensitive(
      DockerHostRef host, String containerId, List<String> command, String operation) {
    return exec.runAsUser(host, containerId, user, command, operation, true, true, timeout);
  }

  /** As above, with {@code stdin} fed to a command that reads exactly that many bytes: where a
   *  credential belongs, since an argv is also in the daemon's {@code exec_create} event. */
  public ExecResult runSensitive(DockerHostRef host, String containerId, List<String> command,
      byte[] stdin, String operation) {
    return exec.runAsUser(host, containerId, user, command, operation, true, true, timeout, stdin);
  }

  /** Several files in one exec; an absent file answers empty. */
  public Map<String, String> readFiles(DockerHostRef host, String containerId, List<String> paths) {
    return framed(host, containerId, paths,
        "marker=\"$1\"; shift; for f in \"$@\"; do printf '%s%s\\n' \"$marker\" \"$f\";"
            + " cat \"$f\" 2>/dev/null || true; done", paths);
  }

  /** Every regular file up to {@code depth} levels under each directory, with its content. */
  public Map<String, String> readTree(
      DockerHostRef host, String containerId, List<String> dirs, int depth, String namePattern) {
    List<String> args = new ArrayList<>(List.of(String.valueOf(depth), namePattern));
    args.addAll(dirs);
    return framed(host, containerId, null,
        "marker=\"$1\"; depth=\"$2\"; name=\"$3\"; shift 3; for d in \"$@\"; do"
            + " find \"$d\" -maxdepth \"$depth\" -type f -name \"$name\" 2>/dev/null | sort |"
            + " while IFS= read -r f; do printf '%s%s\\n' \"$marker\" \"$f\";"
            // a file can go between the find and the cat — every write here renames a temp file
            + " cat \"$f\" 2>/dev/null || true; done; done",
        args);
  }

  /**
   * Runs a script that prints {@code <marker><path>\n<content>} per file. The marker carries a
   * nonce minted for this call, so a file — agents write these — cannot contain its own
   * delimiter. With {@code expected} set, only those keys are accepted.
   */
  private Map<String, String> framed(
      DockerHostRef host, String containerId, List<String> expected, String script,
      List<String> args) {
    Map<String, String> contents = new LinkedHashMap<>();
    if (expected != null) for (String path : expected) contents.put(path, "");
    if (args.isEmpty()) return contents;
    String marker = "==mission-control-" + UUID.randomUUID() + "==";
    List<String> command = new ArrayList<>(List.of("sh", "-c", script, "_", marker));
    command.addAll(args);
    String stdout = run(host, containerId, command).stdout();
    for (String chunk : stdout.split(Pattern.quote(marker))) {
      int newline = chunk.indexOf('\n');
      if (newline < 0) continue;
      String path = chunk.substring(0, newline);
      if (expected == null || contents.containsKey(path)) {
        contents.put(path, chunk.substring(newline + 1));
      }
    }
    return contents;
  }

  /** Writes through a sibling temp file and a rename, so a reader never sees half a file. */
  public void writeFile(
      DockerHostRef host, String containerId, String path, String content, String operation) {
    write(host, containerId, path, content, operation, "");
  }

  /**
   * As {@link #writeFile}, readable by the container's agent user alone — and fed over stdin:
   * what is private is a credential, and an argv word shows in the Docker host's process list
   * and in the daemon's {@code exec_create} event. {@code head -c} reads exactly the body,
   * because the exec's stdin is never half-closed.
   */
  public void writePrivateFile(
      DockerHostRef host, String containerId, String path, String content, String operation) {
    byte[] body = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
    exec.runAsUser(host, containerId, user,
        List.of("sh", "-c", "umask 077; " + writeScript("head -c \"$2\""), "_", path,
            String.valueOf(body.length)),
        operation, true, true, timeout, body);
  }

  private void write(DockerHostRef host, String containerId, String path, String content,
      String operation, String prelude) {
    String body = content == null ? "" : content;
    if (body.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
      throw new IllegalArgumentException("file is too large to write: " + path);
    }
    runSensitive(host, containerId, List.of("sh", "-c",
        prelude + writeScript("printf '%s' \"$2\""), "_", path, body), operation);
  }

  /** {@code $1} is the path; {@code body} is the command whose output becomes the file. */
  private static String writeScript(String body) {
    return "path=\"$1\"; mkdir -p \"$(dirname \"$path\")\"; tmp=\"${path}.mission-control.$$\"; "
        + body + " > \"$tmp\" && mv -f \"$tmp\" \"$path\"";
  }

  public void removeTree(DockerHostRef host, String containerId, String path) {
    run(host, containerId, List.of("sh", "-c", "rm -rf \"$1\"", "_", path));
  }
}
