package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import missioncontrol.agents.api.AgentAuthDto;
import missioncontrol.framework.DockerHostRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Whether an agent is signed in, as {@code claude auth status} says it.
 *
 * <p>Asking starts Claude Code, and the dashboard asks every few seconds, so the answer is kept
 * while the files it follows from stay the same. The check and the question are one exec.
 *
 * <p>An agent is listed whether or not this is known, so nothing here fails and nothing waits long.
 */
@Component
class ClaudeCodeLogin {

  private static final Logger log = LoggerFactory.getLogger(ClaudeCodeLogin.class);

  /** A login can also run out with no file changing. */
  private static final long MAX_AGE_MS = Duration.ofMinutes(10).toMillis();

  /** How long a container is not asked again once a question went unanswered. */
  private static final long REST_MS = Duration.ofMinutes(1).toMillis();

  /**
   * {@code $1} separates the answers; then a directory and the stamp last seen there, per agent.
   * The stamp is a checksum of checksums: enough to notice a change, and nothing about a key can
   * be read out of it. {@code auth status} exits 1 for "signed out", which is an answer.
   * One that hangs is cut off, and after 20 seconds no other is asked.
   */
  private static final String SCRIPT = """
      marker="$1"; shift
      end=$(($(date +%s) + 20))
      while [ $# -gt 0 ]; do
        stamp="$(cd "$1" && cksum .credentials.json .api-key settings.json 2>/dev/null | cksum)"
        printf '%s%s\\n%s\\n' "$marker" "$1" "$stamp"
        [ "$stamp" = "$2" ] || [ "$(date +%s)" -ge "$end" ] \\
          || CLAUDE_CONFIG_DIR="$1" timeout 10 claude auth status 2>/dev/null || true
        shift 2
      done""";

  private record Known(String stamp, AgentAuthDto auth, long at) {}

  private final ClaudeCodeContainer container;
  private final Map<String, Known> known = new ConcurrentHashMap<>();
  /** By container: when it last left a question unanswered. */
  private final Map<String, Long> unanswered = new ConcurrentHashMap<>();

  ClaudeCodeLogin(ClaudeCodeContainer container) {
    this.container = container;
  }

  /** By agent name. One that could not be asked is missing: unknown, not signed out. */
  Map<String, AgentAuthDto> read(DockerHostRef host, String containerId, List<String> names) {
    if (names.isEmpty()) return Map.of();
    long now = System.currentTimeMillis();
    known.values().removeIf(last -> now - last.at() > MAX_AGE_MS);
    if (now - unanswered.getOrDefault(containerId, 0L) < REST_MS) return held(containerId, names);
    String marker = "==mission-control-" + UUID.randomUUID() + "==";
    List<String> command = new ArrayList<>(List.of("sh", "-c", SCRIPT, "_", marker));
    for (String name : names) {
      Known held = known.get(key(containerId, name));
      command.add(ClaudeCodePaths.configDir(name));
      command.add(held == null ? "" : held.stamp());
    }
    String answers;
    try {
      answers = container.run(host, containerId, command).stdout();
    } catch (RuntimeException failure) {
      // a container that is gone is noticed by the reads this belongs to
      log.debug("claude auth status in {} was not answered: {}", containerId, failure.getMessage());
      unanswered.put(containerId, System.currentTimeMillis());
      return held(containerId, names);
    }
    Map<String, AgentAuthDto> found = new HashMap<>();
    for (String chunk : answers.split(Pattern.quote(marker))) {
      String[] parts = chunk.split("\n", 3);
      if (parts.length < 2) continue;
      String name = parts[0].substring(parts[0].lastIndexOf('/') + 1);
      String key = key(containerId, name);
      String answer = parts.length < 3 ? "" : parts[2].trim();
      Known held = known.get(key);
      if (!answer.isEmpty()) {
        AgentAuthDto auth = parse(answer);
        if (auth == null) {
          log.debug("claude auth status of {} in {} is not what was expected", name, containerId);
          known.remove(key);
          continue;
        }
        held = new Known(parts[1], auth, now);
        known.put(key, held);
      }
      if (held != null && held.stamp().equals(parts[1])) found.put(name, held.auth());
      else unanswered.put(containerId, System.currentTimeMillis());
    }
    return found;
  }

  /** What was last heard. */
  private Map<String, AgentAuthDto> held(String containerId, List<String> names) {
    Map<String, AgentAuthDto> held = new HashMap<>();
    for (String name : names) {
      Known last = known.get(key(containerId, name));
      if (last != null) held.put(name, last.auth());
    }
    return held;
  }

  private static String key(String containerId, String name) {
    return containerId + '/' + name;
  }

  /** Picks out three fields. The answer also holds the account's email and organisation, so it is
   *  never logged, stored or passed on whole. */
  static AgentAuthDto parse(String json) {
    try {
      JsonNode status = ClaudeCodeSettings.JSON.readTree(json);
      if (!status.path("loggedIn").isBoolean()) return null;
      if (!status.path("loggedIn").asBoolean()) return new AgentAuthDto(false, null, null);
      return new AgentAuthDto(true, text(status, "authMethod"), text(status, "subscriptionType"));
    } catch (JsonProcessingException e) {
      return null;
    }
  }

  private static String text(JsonNode node, String field) {
    String value = node.path(field).asText("");
    return value.isBlank() ? null : value;
  }
}
