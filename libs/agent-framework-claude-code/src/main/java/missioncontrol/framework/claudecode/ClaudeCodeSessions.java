package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.databind.JsonNode;
import missioncontrol.agents.api.SessionDto;
import missioncontrol.agents.api.SessionPageDto;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.SessionExport;
import missioncontrol.framework.UpstreamUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * An agent's recorded conversations, read-only. {@code sessions.js} does the reading inside the
 * container, where the image has node, so a transcript of many megabytes is reduced there rather
 * than here.
 */
@Component
class ClaudeCodeSessions {

  static final int MAX_LIMIT = 500;

  private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*");
  private static final String SCRIPT = script();

  private final ClaudeCodeContainer container;

  ClaudeCodeSessions(ClaudeCodeContainer container) {
    this.container = container;
  }

  private static String script() {
    try (InputStream in = ClaudeCodeSessions.class.getResourceAsStream("sessions.js")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private String run(
      DockerHostRef host, String containerId, String profileName, String mode, String... args) {
    List<String> command = new ArrayList<>(List.of("node", "-e", SCRIPT, "--", mode,
        ClaudeCodePaths.transcripts(ClaudeCodePaths.configDir(profileName))));
    command.addAll(List.of(args));
    return container.run(host, containerId, command).stdout();
  }

  private JsonNode json(
      DockerHostRef host, String containerId, String profileName, String mode, String... args) {
    try {
      return ClaudeCodeSettings.JSON.readTree(run(host, containerId, profileName, mode, args));
    } catch (IOException e) {
      throw new UpstreamUnavailableException(
          "the sessions of " + profileName + " answered with something that is not JSON", e);
    }
  }

  SessionPageDto list(
      DockerHostRef host, String containerId, String profileName, int limit, int offset) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
    }
    if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
    JsonNode page = json(host, containerId, profileName, "list",
        String.valueOf(limit), String.valueOf(offset));
    List<SessionDto> rows = new ArrayList<>();
    for (JsonNode row : page.path("rows")) {
      String title = row.path("title").asText();
      rows.add(new SessionDto(row.path("id").asText(), title.isBlank() ? "(untitled session)" : title,
          row.path("platform").asText(), row.path("startedAt").asLong(),
          row.path("messages").asInt(),
          // a transcript never says it is finished, or that it is still open
          "closed"));
    }
    return new SessionPageDto(rows, page.path("total").asInt(), 0, limit, offset);
  }

  private List<String> refs(DockerHostRef host, String containerId, String profileName) {
    List<String> refs = new ArrayList<>();
    json(host, containerId, profileName, "refs").forEach(ref -> refs.add(ref.asText()));
    return refs;
  }

  int count(DockerHostRef host, String containerId, String profileName) {
    return refs(host, containerId, profileName).size();
  }

  /** One exec per session: a transcript can be megabytes, and a page of them would sit in memory. */
  void export(DockerHostRef host, String containerId, Map<String, Integer> expected, OutputStream out)
      throws IOException {
    SessionExport.write(out, containerId, expected, (profileName, sink) -> {
      for (String ref : refs(host, containerId, profileName)) {
        sink.accept(run(host, containerId, profileName, "raw", profileName, ref));
      }
    });
  }

  String readMessages(DockerHostRef host, String containerId, String profileName, String sessionId) {
    if (sessionId == null || !SESSION_ID.matcher(sessionId).matches()) {
      throw new IllegalArgumentException("invalid session id");
    }
    return run(host, containerId, profileName, "read", sessionId);
  }
}
