package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import missioncontrol.framework.ContainerExec;
import missioncontrol.framework.DockerHostRef;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A container that is a temp directory: every script this library sends is really run, by the
 * local {@code sh} and {@code node}, with {@code /data} moved below {@link #root}.
 *
 * <p>Only {@code claude} is played, by the script in {@code fake-claude}: it says what of the
 * real one it reproduces, and which files under {@code /data/.fake} steer it. {@code claude-agent}
 * is the image's own.
 */
final class LocalContainer implements ContainerExec {

  static final DockerHostRef HOST = new DockerHostRef("dh-test", "unix:///sock");

  private static final ObjectMapper JSON = new ObjectMapper();

  final Path root;
  /** Thrown by every command that holds this text: a daemon that gives up on it. */
  String failing;

  LocalContainer(Path root) {
    this.root = root;
    try {
      Path bin = Files.createDirectories(root.resolve("bin"));
      install(bin.resolve("claude"),
          Files.readString(Path.of("src/test/resources/fake-claude/claude")));
      // macOS has none
      install(bin.resolve("timeout"), "#!/bin/sh\nexec perl -e 'alarm shift; exec @ARGV' \"$@\"\n");
      install(bin.resolve("claude-agent"),
          moved(Files.readString(Path.of("../../deploy/claude-code/claude-agent"))));
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private static void install(Path file, String script) throws IOException {
    Files.writeString(file, script);
    if (!file.toFile().setExecutable(true)) throw new IOException("not executable: " + file);
  }

  /** The argv of every {@code claude} that was run, oldest first. */
  List<List<String>> claude() throws IOException {
    if (!Files.exists(file("/data/.fake/calls"))) return List.of();
    List<List<String>> calls = new ArrayList<>();
    for (String line : read("/data/.fake/calls").lines().toList()) {
      calls.add(JSON.readValue(line, new TypeReference<List<String>>() {}));
    }
    return calls;
  }

  private String moved(String text) {
    return text.replace(ClaudeCodePaths.DATA_DIR + "/", root + "/data/");
  }

  Path file(String path) {
    return Path.of(root + path);
  }

  String read(String path) throws IOException {
    return Files.readString(file(path));
  }

  void write(String path, String body) throws IOException {
    Files.createDirectories(file(path).getParent());
    Files.writeString(file(path), body);
  }

  @Override
  public ExecResult runAsUser(DockerHostRef host, String containerId, String user,
      List<String> command, String operation, boolean check, boolean sensitive, Duration timeout) {
    if (failing != null && command.toString().contains(failing)) {
      throw new IllegalStateException("timed out");
    }
    try {
      ExecResult result = local(command, null);
      if (check && result.exitCode() != 0) {
        throw new IllegalStateException(operation + (sensitive ? "" : ": " + result.stderr()));
      }
      return result;
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Override
  public ExecResult runAsUser(DockerHostRef host, String containerId, String user,
      List<String> command, String operation, boolean check, boolean sensitive, Duration timeout,
      byte[] stdin) {
    // a body on stdin is a private file: it must never also be an argument
    if (command.contains(new String(stdin, StandardCharsets.UTF_8))) {
      throw new AssertionError("a private body travelled as an argument");
    }
    try {
      ExecResult result = local(command, stdin);
      if (check && result.exitCode() != 0) throw new IllegalStateException(operation);
      return result;
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private ExecResult local(List<String> command, byte[] stdin) throws IOException {
    Path err = Files.createTempFile("claude-code", ".err");
    try {
      ProcessBuilder builder = new ProcessBuilder(command.stream().map(this::moved).toList())
          .redirectError(err.toFile());
      builder.environment().merge("PATH", root + "/bin", (path, bin) -> bin + ":" + path);
      Process process = builder.start();
      // left open, as the daemon leaves it: the script has to stop at the byte count by itself
      if (stdin != null) {
        process.getOutputStream().write(stdin);
        process.getOutputStream().flush();
      }
      String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return new ExecResult(process.waitFor(), out.replace(root + "/data/", "/data/"),
          Files.readString(err));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    } finally {
      Files.deleteIfExists(err);
    }
  }
}
