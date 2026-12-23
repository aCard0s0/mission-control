package missioncontrol.framework.openclaw;

import missioncontrol.framework.ContainerExec;
import missioncontrol.framework.ContainerExec.ExecResult;
import missioncontrol.framework.DockerHostRef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Every read and write this library makes inside an OpenClaw container. Paths and values
 * always travel as argv, never interpolated into a script.
 */
@Component
class OpenClawContainer {

  static final String USER = "node";

  /** The CLI is a Node process that takes ~2s to start, so its budget is generous. */
  // measured against 2026.12.18 with the gateway up: a CLI call that writes config goes through
  // the gateway and takes 13-30 s on an idle host, so 60 s failed creates on a merely busy one
  private static final Duration TIMEOUT = Duration.ofSeconds(180);

  /**
   * ponytail: a file body travels as one argv word, which Linux caps at 131071 bytes. Souls,
   * memories and skill files fit; feed it over stdin (as the Hermes library does) when one
   * does not.
   */
  static final int MAX_BODY_BYTES = 131_071;

  private final ContainerExec exec;

  OpenClawContainer(ContainerExec exec) {
    this.exec = exec;
  }

  ExecResult run(DockerHostRef host, String containerId, List<String> command) {
    return exec.runAsUser(host, containerId, USER, command, "OpenClaw command", true, false, TIMEOUT);
  }

  /** As {@link #run}, with the argv kept out of errors and logs — it carries a credential. */
  ExecResult runSensitive(
      DockerHostRef host, String containerId, List<String> command, String operation) {
    return exec.runAsUser(host, containerId, USER, command, operation, true, true, TIMEOUT);
  }

  /** {@code openclaw <args>}, failing on a non-zero exit. */
  ExecResult cli(DockerHostRef host, String containerId, String... args) {
    List<String> command = new ArrayList<>(List.of("openclaw"));
    command.addAll(List.of(args));
    return run(host, containerId, command);
  }

  /** Several files in one exec; an absent file answers empty. */
  Map<String, String> readFiles(DockerHostRef host, String containerId, List<String> paths) {
    return framed(host, containerId, paths,
        "marker=\"$1\"; shift; for f in \"$@\"; do printf '%s%s\\n' \"$marker\" \"$f\";"
            + " cat \"$f\" 2>/dev/null || true; done", paths);
  }

  /** Every regular file up to {@code depth} levels under each directory, with its content. */
  Map<String, String> readTree(
      DockerHostRef host, String containerId, List<String> dirs, int depth, String namePattern) {
    List<String> args = new ArrayList<>(List.of(String.valueOf(depth), namePattern));
    args.addAll(dirs);
    return framed(host, containerId, null,
        "marker=\"$1\"; depth=\"$2\"; name=\"$3\"; shift 3; for d in \"$@\"; do"
            + " find \"$d\" -maxdepth \"$depth\" -type f -name \"$name\" 2>/dev/null | sort |"
            + " while IFS= read -r f; do printf '%s%s\\n' \"$marker\" \"$f\"; cat \"$f\"; done; done",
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
  void writeFile(DockerHostRef host, String containerId, String path, String content, String operation) {
    String body = content == null ? "" : content;
    if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
      throw new IllegalArgumentException("file is too large to write: " + path);
    }
    runSensitive(host, containerId, List.of("sh", "-c",
        "path=\"$1\"; mkdir -p \"$(dirname \"$path\")\"; tmp=\"${path}.mission-control.$$\";"
            + " printf '%s' \"$2\" > \"$tmp\" && mv -f \"$tmp\" \"$path\"",
        "_", path, body), operation);
  }

  void removeTree(DockerHostRef host, String containerId, String path) {
    run(host, containerId, List.of("sh", "-c", "rm -rf \"$1\"", "_", path));
  }
}
