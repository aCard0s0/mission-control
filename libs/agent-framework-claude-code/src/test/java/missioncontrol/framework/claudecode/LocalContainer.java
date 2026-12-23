package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 * <p>Only {@code claude} is played here. What it does with an MCP server — refuse a name it
 * holds, refuse an unknown one, keep them in {@code .claude.json} — is what 2.1.357 was seen to
 * do in a container of the real image.
 */
final class LocalContainer implements ContainerExec {

  static final DockerHostRef HOST = new DockerHostRef("dh-test", "unix:///sock");

  private static final ObjectMapper JSON = new ObjectMapper();

  final Path root;
  final List<List<String>> claude = new ArrayList<>();
  /** What {@code claude agents --json} prints. */
  String agents = "[]";
  /** An {@code add-json} body holding this is refused, as a bad definition is. */
  String refused = "\0";

  LocalContainer(Path root) {
    this.root = root;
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
    try {
      ExecResult result = "env".equals(command.getFirst()) ? claude(command) : local(command, null);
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
    List<String> moved = command.stream()
        .map(arg -> arg.replace(ClaudeCodePaths.DATA_DIR + "/", root + "/data/")).toList();
    Path err = Files.createTempFile("claude-code", ".err");
    try {
      Process process = new ProcessBuilder(moved).redirectError(err.toFile()).start();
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

  private ExecResult claude(List<String> command) throws IOException {
    List<String> args = command.subList(3, command.size());
    claude.add(args);
    if ("agents".equals(args.getFirst())) return new ExecResult(0, agents, "");

    String state = command.get(1).substring("CLAUDE_CONFIG_DIR=".length()) + "/.claude.json";
    ObjectNode json = Files.exists(file(state))
        ? (ObjectNode) JSON.readTree(read(state)) : JSON.createObjectNode();
    ObjectNode servers = json.withObject("/mcpServers");
    String name = args.get(4);
    if ("remove".equals(args.get(1))) {
      if (servers.remove(name) == null) return new ExecResult(1, "", "No MCP server found");
    } else {
      if (servers.has(name)) return new ExecResult(1, "", "MCP server already exists");
      if (args.get(5).contains(refused)) return new ExecResult(1, "", "Invalid configuration");
      servers.set(name, JSON.readTree(args.get(5)));
    }
    write(state, json.toString());
    return new ExecResult(0, "", "");
  }
}
