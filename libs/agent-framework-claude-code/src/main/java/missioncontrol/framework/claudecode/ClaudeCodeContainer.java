package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import missioncontrol.framework.ContainerExec;
import missioncontrol.framework.ContainerFiles;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.ResourceConflictException;
import missioncontrol.framework.UpstreamUnavailableException;
import org.springframework.stereotype.Component;

/** Every read and write this library makes inside a Claude Code container. */
@Component
class ClaudeCodeContainer extends ContainerFiles {

  static final String USER = "node";

  private static final Duration TIMEOUT = Duration.ofSeconds(60);

  ClaudeCodeContainer(ContainerExec exec) {
    super(exec, USER, "Claude Code command", TIMEOUT);
  }

  /** A node script shipped beside this class, run in the container with {@code node -e}. */
  static String script(String name) {
    try (InputStream in = ClaudeCodeContainer.class.getResourceAsStream(name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static final String COMMON = script("common.js");

  /**
   * Runs one operation of {@code files.js} or {@code runs.js}; {@code common.js} says what they
   * read and print. A refusal comes back as the exception the server has a status for.
   *
   * @param stdin a body too long or too private to be an argument, or null
   */
  <T> T call(DockerHostRef host, String containerId, String script, String operation, String folder,
      ObjectNode args, byte[] stdin, Class<T> type) {
    List<String> command =
        List.of("node", "-e", COMMON + script, "--", operation, folder, args.toString());
    String stdout = (stdin == null ? run(host, containerId, command)
        : runSensitive(host, containerId, command, stdin, operation)).stdout();
    try {
      JsonNode answer = ClaudeCodeSettings.JSON.readTree(stdout);
      if (!answer.has("refused")) return ClaudeCodeSettings.JSON.treeToValue(answer, type);
      String message = answer.path("message").asText();
      throw switch (answer.path("refused").asText()) {
        case "missing" -> new NoSuchElementException(message);
        case "conflict" -> new ResourceConflictException(message);
        default -> new IllegalArgumentException(message);
      };
    } catch (JsonProcessingException e) {
      throw new UpstreamUnavailableException("the container did not answer in JSON", e);
    }
  }

  /** {@code claude <args>} as one agent. */
  static List<String> claude(String profileName, String... args) {
    List<String> command = new ArrayList<>(List.of(
        "env", "CLAUDE_CONFIG_DIR=" + ClaudeCodePaths.configDir(profileName), "claude"));
    command.addAll(List.of(args));
    return command;
  }
}
