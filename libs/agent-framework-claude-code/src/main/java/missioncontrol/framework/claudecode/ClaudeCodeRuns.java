package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import missioncontrol.agents.api.RunDto;
import missioncontrol.agents.api.RunRequest;
import missioncontrol.agents.api.RunSettingsDto;
import missioncontrol.framework.AgentRuns;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.LogLineDto;
import org.springframework.stereotype.Component;

/** {@code claude -p} for an agent, kept in the container by {@code runs.js}. */
@Component
class ClaudeCodeRuns implements AgentRuns {

  private static final String SCRIPT = ClaudeCodeContainer.script("runs.js");

  /** {@code max} lasts for one run: Claude Code does not take it from its settings either. */
  private static final List<String> SAVED_EFFORTS = List.of("low", "medium", "high", "xhigh");
  private static final List<String> EFFORTS = List.of("low", "medium", "high", "xhigh", "max");

  private static final String PLAN = "plan";

  /** Not {@code bypassPermissions}: no agent of Mission Control works without any rule. */
  private static final List<String> MODES =
      List.of("default", "acceptEdits", "auto", "dontAsk", PLAN);
  private static final List<String> WIDENING_MODES = List.of("acceptEdits", "auto");

  private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/\\[\\]-]{0,99}");

  /** {@code Read}, {@code Bash(git log *)}, {@code mcp__github__*}. Never an option, nor two rules
   *  in one: Claude Code splits these at commas. */
  private static final Pattern RULE =
      Pattern.compile("[A-Za-z][A-Za-z0-9_*-]{0,199}(\\([^\\p{Cntrl}]{1,500}\\))?");

  private final ClaudeCodeContainer container;
  private final ClaudeCodeSettings settings;
  private final Map<String, Object> launching = new ConcurrentHashMap<>();

  ClaudeCodeRuns(ClaudeCodeContainer container, ClaudeCodeSettings settings) {
    this.container = container;
    this.settings = settings;
  }

  @Override
  public void check(RunRequest request) {
    if (request.model() != null && !MODEL.matcher(request.model()).matches()) {
      throw new IllegalArgumentException("not a model name: " + request.model());
    }
    oneOf("effort", request.effort(), EFFORTS);
    oneOf("permissionMode", request.permissionMode(), MODES);
    rules("allowedTools", request.allowedTools());
    rules("disallowedTools", request.disallowedTools());
  }

  private static void oneOf(String field, String value, List<String> known) {
    if (value != null && !known.contains(value)) {
      throw new IllegalArgumentException(field + " must be one of " + String.join(", ", known));
    }
  }

  private static void rules(String field, List<String> rules) {
    if (rules == null) return;
    for (String rule : rules) {
      if (rule == null || !RULE.matcher(rule).matches()) {
        throw new IllegalArgumentException(field + " holds what is not a permission rule: " + rule
            + " — write Read, Bash(git log *) or mcp__server__tool, one rule an entry");
      }
    }
  }

  /** {@code plan} is the one mode that holds back what the allow rules name, so any other widens it. */
  @Override
  public boolean widens(RunRequest request, RunSettingsDto saved) {
    String mode = request.permissionMode();
    return request.allowedTools() != null && !request.allowedTools().isEmpty()
        || mode != null && (WIDENING_MODES.contains(mode)
            || PLAN.equals(saved.permissionMode()) && !PLAN.equals(mode));
  }

  @Override
  public RunDto start(DockerHostRef host, String containerId, String name, String runId, RunRequest request) {
    check(request);
    byte[] prompt = request.prompt().getBytes(StandardCharsets.UTF_8);
    ObjectNode args = run(runId).put("length", prompt.length)
        .put("model", request.model()).put("effort", request.effort())
        .put("permissionMode", request.permissionMode())
        .put("timeoutSeconds", request.timeoutSeconds() == null
            ? DEFAULT_TIMEOUT_SECONDS : request.timeoutSeconds());
    args.set("allowedTools", ClaudeCodeSettings.JSON.valueToTree(request.allowedTools()));
    args.set("disallowedTools", ClaudeCodeSettings.JSON.valueToTree(request.disallowedTools()));
    // the script gives each run its place in the queue, which two at once would both take
    synchronized (launching.computeIfAbsent(containerId + '/' + name, key -> new Object())) {
      return call(host, containerId, name, "start", args, prompt, RunDto.class);
    }
  }

  private record Listing(List<RunDto> runs) {}

  @Override
  public List<RunDto> list(DockerHostRef host, String containerId, String name, int limit) {
    return call(host, containerId, name, "list", args().put("limit", limit), null, Listing.class).runs();
  }

  @Override
  public RunDto get(DockerHostRef host, String containerId, String name, String runId) {
    return call(host, containerId, name, "get", run(runId), null, RunDto.class);
  }

  @Override
  public RunDto cancel(DockerHostRef host, String containerId, String name, String runId) {
    return call(host, containerId, name, "cancel", run(runId), null, RunDto.class);
  }

  private record Log(List<LogLineDto> lines) {}

  List<LogLineDto> logs(DockerHostRef host, String containerId, String name, int tail) {
    return call(host, containerId, name, "logs", args().put("tail", tail), null, Log.class).lines();
  }

  private static ObjectNode args() {
    return ClaudeCodeSettings.JSON.createObjectNode();
  }

  private static ObjectNode run(String runId) {
    // it becomes the name of a folder
    if (runId == null || !runId.matches("[A-Za-z0-9-]{1,64}")) {
      throw new IllegalArgumentException("not a run id");
    }
    return args().put("runId", runId);
  }

  private <T> T call(DockerHostRef host, String containerId, String name, String operation,
      ObjectNode args, byte[] stdin, Class<T> type) {
    return container.call(host, containerId, SCRIPT, operation, ClaudeCodePaths.configDir(name),
        args, stdin, type);
  }

  // ── settings ───────────────────────────────────────────────────────────────

  @Override
  public RunSettingsDto settings(DockerHostRef host, String containerId, String name) {
    return shown(settings.read(host, containerId, name));
  }

  private static RunSettingsDto shown(ObjectNode settings) {
    JsonNode permissions = settings.path("permissions");
    String effort = settings.path("effortLevel").asText();
    String mode = permissions.path("defaultMode").asText();
    // a value a run would not use is not shown as if it did
    return new RunSettingsDto(SAVED_EFFORTS.contains(effort) ? effort : null,
        MODES.contains(mode) ? mode : null,
        texts(permissions.path("allow")), texts(permissions.path("deny")));
  }

  private static List<String> texts(JsonNode array) {
    List<String> texts = new ArrayList<>();
    array.forEach(item -> texts.add(item.asText()));
    return texts;
  }

  @Override
  public RunSettingsDto saveSettings(
      DockerHostRef host, String containerId, String name, RunSettingsDto wanted) {
    if (!"".equals(wanted.effort())) oneOf("effort", wanted.effort(), SAVED_EFFORTS);
    if (!"".equals(wanted.permissionMode())) oneOf("permissionMode", wanted.permissionMode(), MODES);
    rules("allow", wanted.allow());
    rules("deny", wanted.deny());
    settings.edit(host, containerId, name, json -> {
      put(json, "effortLevel", wanted.effort());
      ObjectNode permissions = json.get("permissions") instanceof ObjectNode there
          ? there : json.objectNode();
      put(permissions, "defaultMode", wanted.permissionMode());
      put(permissions, "allow", wanted.allow());
      put(permissions, "deny", wanted.deny());
      if (permissions.isEmpty()) json.remove("permissions"); else json.set("permissions", permissions);
    });
    return settings(host, containerId, name);
  }

  private static void put(ObjectNode json, String key, String value) {
    if (value == null) return;
    if (value.isEmpty()) json.remove(key); else json.put(key, value);
  }

  private static void put(ObjectNode json, String key, List<String> values) {
    if (values == null) return;
    if (values.isEmpty()) json.remove(key);
    else json.set(key, ClaudeCodeSettings.JSON.valueToTree(values));
  }
}
