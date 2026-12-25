package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.Secrets;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/** An agent's {@code settings.json}: the few keys Mission Control owns in it, and its API key. */
@Component
class ClaudeCodeSettings {

  static final ObjectMapper JSON = new ObjectMapper();

  private final ClaudeCodeContainer container;

  ClaudeCodeSettings(ClaudeCodeContainer container) {
    this.container = container;
  }

  /** An absent file is an empty object; an unreadable one is an error, never overwritten. */
  static ObjectNode parse(String raw, String file) {
    if (raw == null || raw.isBlank()) return JSON.createObjectNode();
    try {
      if (JSON.readTree(raw) instanceof ObjectNode object) return object;
    } catch (Exception unreadable) {
      // the parser quotes what it choked on, and these files hold credentials
      throw new IllegalStateException(file + " is not valid JSON — fix it from the terminal");
    }
    throw new IllegalStateException(file + " is not a JSON object — fix it from the terminal");
  }

  /** The settings of an agent that exists. Without the check, a write to an unknown name would
   *  make its directory, and so an agent. */
  private ObjectNode read(DockerHostRef host, String containerId, String name) {
    String path = ClaudeCodePaths.settings(ClaudeCodePaths.configDir(name));
    String raw = container.readFiles(host, containerId, List.of(path)).get(path);
    if (raw.isBlank()) throw new NoSuchElementException("no settings.json for agent: " + name);
    return parse(raw, "settings.json");
  }

  /**
   * Changes the settings in place, keeping every key that is not ours.
   *
   * <p>ponytail: one lock for every agent of every container, held for two short execs; key it
   * by agent if edits ever queue. It does not see Claude Code itself, which writes this file
   * when an operator changes a setting inside a session.
   */
  synchronized void edit(
      DockerHostRef host, String containerId, String name, Consumer<ObjectNode> change) {
    ObjectNode settings = read(host, containerId, name);
    change.accept(settings);
    container.writePrivateFile(host, containerId,
        ClaudeCodePaths.settings(ClaudeCodePaths.configDir(name)),
        settings.toPrettyString() + "\n", "write agent settings");
  }

  /**
   * The key goes to a file of its own, which the settings only point at: {@code settings.json}
   * is shown in the dashboard, and copied around by people who expect no secret in it.
   */
  void writeApiKey(DockerHostRef host, String containerId, String name, String key) {
    if (key.isBlank() || key.contains("\n") || key.contains("\r")) {
      throw new IllegalArgumentException("an API key is one non-empty line");
    }
    read(host, containerId, name);
    // a valid name holds no shell metacharacter, so the path needs no quoting here
    String path = ClaudeCodePaths.apiKey(ClaudeCodePaths.configDir(name));
    container.writePrivateFile(host, containerId, path, key.trim(), "write provider API key");
    edit(host, containerId, name, settings -> settings.put("apiKeyHelper", "cat " + path));
  }

  /** The settings as shown: {@code env} may carry credentials, so its values are masked. */
  static String redacted(ObjectNode settings) {
    ObjectNode shown = settings.deepCopy();
    if (shown.get("env") instanceof ObjectNode env) {
      List<String> keys = new ArrayList<>();
      env.fieldNames().forEachRemaining(keys::add);
      for (String key : keys) {
        JsonNode value = env.get(key);
        env.put(key, Secrets.mask(value.asText()));
      }
    }
    return shown.toPrettyString();
  }
}
