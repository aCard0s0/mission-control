package missioncontrol.framework.openclaw;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import missioncontrol.agents.api.AgentMcpServerDto;
import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.agents.api.ContainerActivityDto;
import missioncontrol.agents.api.GatewayDto;
import missioncontrol.agents.api.IntegrationDto;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.agents.api.SessionPageDto;
import missioncontrol.agents.api.SkillContentDto;
import missioncontrol.agents.api.SkillDto;
import missioncontrol.agents.api.SkillFilesDto;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.ContainerNotRunningException;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.LogLineDto;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.framework.ModelProviderRegistry;
import missioncontrol.framework.ProfileSpec;
import missioncontrol.framework.Secrets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * An OpenClaw container's agents, as Mission Control profiles.
 *
 * <p>Reads go to the files OpenClaw owns — {@code openclaw.json} and each agent's workspace —
 * because the agents page polls and the CLI is a Node process that takes about two seconds to
 * start. Writes to {@code openclaw.json} go through the {@code openclaw} CLI, so its strict
 * validation, its journal and its hot reload stay in the loop; nothing here edits that file.
 *
 * <p>Three things are per container in OpenClaw and per profile in the dashboard's model, and
 * a reader should know it: MCP servers ({@code mcp.servers}), provider API keys (the state
 * directory's {@code .env}) and the gateway log. Every profile of a container shows the same
 * ones, and a change made through one is a change for all.
 */
@Service
class OpenClawProfiles implements AgentProfiles {

  private static final Logger log = LoggerFactory.getLogger(OpenClawProfiles.class);

  /** The CLI writes strict JSON; an operator editing by hand may use the JSON5 it also reads. */
  private static final ObjectMapper JSON = JsonMapper.builder()
      .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_SINGLE_QUOTES,
          JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES, JsonReadFeature.ALLOW_TRAILING_COMMA)
      .build();

  private final Set<String> creating = ConcurrentHashMap.newKeySet();
  private final OpenClawContainer container;

  OpenClawProfiles(OpenClawContainer container) {
    this.container = container;
  }

  // ── inventory ──────────────────────────────────────────────────────────────

  @Override
  public List<AgentProfileDto> list(DockerHostRef host, String containerId) {
    try {
      JsonNode config = readConfig(host, containerId);
      List<AgentProfileDto> profiles = new ArrayList<>();
      for (String name : names(config)) {
        if (creating.contains(key(containerId, name))) continue;
        profiles.add(readProfile(host, containerId, name, config));
      }
      return profiles;
    } catch (ContainerNotRunningException stopped) {
      return List.of();
    }
  }

  @Override
  public AgentProfileDto get(DockerHostRef host, String containerId, String name) {
    return readProfile(host, containerId, name, readConfig(host, containerId));
  }

  private JsonNode readConfig(DockerHostRef host, String containerId) {
    String raw = container.readFiles(host, containerId, List.of(OpenClawPaths.CONFIG_FILE))
        .get(OpenClawPaths.CONFIG_FILE);
    return parseConfig(raw);
  }

  /** A fresh container has no config file yet; that is an empty config, not an error. */
  static JsonNode parseConfig(String raw) {
    if (raw == null || raw.isBlank()) return JSON.createObjectNode();
    try {
      return JSON.readTree(raw);
    } catch (Exception unreadable) {
      throw new IllegalStateException("openclaw.json could not be read: " + unreadable.getMessage());
    }
  }

  /** {@code default} first, then every agent the config declares whose id is a usable name. */
  static List<String> names(JsonNode config) {
    List<String> names = new ArrayList<>(List.of(OpenClawPaths.DEFAULT_PROFILE));
    config.path("agents").path("entries").fieldNames().forEachRemaining(id -> {
      if (!OpenClawPaths.MAIN_AGENT.equals(id) && OpenClawPaths.isValidName(id)) names.add(id);
    });
    return names;
  }

  private static JsonNode entry(JsonNode config, String name) {
    return config.path("agents").path("entries").path(OpenClawPaths.agentId(name));
  }

  /** The workspace the config records, else where Mission Control would have created it. */
  static String workspace(JsonNode config, String name) {
    String recorded = entry(config, name).path("workspace").asText("");
    return recorded.startsWith("/") ? recorded : OpenClawPaths.defaultWorkspace(name);
  }

  /** {@code provider/model}: the agent's own, else the defaults'; split on the first slash. */
  static String[] model(JsonNode config, String name) {
    String ref = modelRef(entry(config, name).path("model"));
    if (ref.isBlank()) ref = modelRef(config.path("agents").path("defaults").path("model"));
    int slash = ref.indexOf('/');
    return slash < 0 ? new String[] {"", ref} : new String[] {ref.substring(0, slash), ref.substring(slash + 1)};
  }

  private static String modelRef(JsonNode model) {
    return model.isTextual() ? model.asText() : model.path("primary").asText("");
  }

  private void requireProfile(JsonNode config, String name) {
    OpenClawPaths.agentId(name);
    if (!names(config).contains(name)) {
      throw new NoSuchElementException("unknown agent profile: " + name);
    }
  }

  private AgentProfileDto readProfile(
      DockerHostRef host, String containerId, String name, JsonNode config) {
    requireProfile(config, name);
    String workspace = workspace(config, name);
    Map<String, String> documents = container.readFiles(host, containerId, List.of(
        workspace + "/SOUL.md", workspace + "/MEMORY.md", OpenClawPaths.ENV_FILE));
    String[] model = model(config, name);
    String envVar = ModelProviderRegistry.envVar(model[0]);
    String apiKey = envVar == null ? null : parseEnv(documents.get(OpenClawPaths.ENV_FILE)).get(envVar);
    boolean isDefault = OpenClawPaths.DEFAULT_PROFILE.equals(name);
    return new AgentProfileDto(
        containerId + "--" + name,
        containerId,
        name,
        isDefault ? "Default agent" : "Agent",
        "idle",
        model[0],
        model[1],
        apiKey == null ? "" : Secrets.mask(apiKey),
        workspace,
        documents.get(workspace + "/SOUL.md"),
        documents.get(workspace + "/MEMORY.md"),
        // the agent's own entry, read-only: the file as a whole is the gateway's, and holds
        // its token and every other agent
        entry(config, name).isMissingNode() ? "{}" : entry(config, name).toPrettyString(),
        listSkills(host, containerId, workspace),
        mcpServers(config),
        List.of(),
        GatewayDto.unknown(),
        System.currentTimeMillis());
  }

  static Map<String, String> parseEnv(String env) {
    Map<String, String> values = new LinkedHashMap<>();
    if (env == null) return values;
    for (String line : env.split("\n")) {
      String trimmed = line.trim();
      int eq = trimmed.indexOf('=');
      if (trimmed.startsWith("#") || eq <= 0) continue;
      values.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
    }
    return values;
  }

  // ── lifecycle ──────────────────────────────────────────────────────────────

  static List<String> addAgentCommand(String profileName) {
    return List.of("openclaw", "agents", "add", OpenClawPaths.agentId(profileName),
        "--workspace", OpenClawPaths.defaultWorkspace(profileName), "--non-interactive", "--json");
  }

  @Override
  public AgentProfileDto create(DockerHostRef host, ProfileSpec spec) {
    String name = createProfileBare(host, spec);
    return get(host, spec.containerId(), name);
  }

  @Override
  public String createProfileBare(DockerHostRef host, ProfileSpec spec) {
    if (spec.cloneFrom() != null) {
      throw new UnsupportedOperationException("OpenClaw agents cannot be cloned");
    }
    String name = spec.name();
    String containerId = spec.containerId();
    if (OpenClawPaths.DEFAULT_PROFILE.equals(name)) {
      throw new IllegalArgumentException("the default agent already exists");
    }
    List<String> command = addAgentCommand(name);
    String key = key(containerId, name);
    boolean marked = creating.add(key);
    boolean created = false;
    try {
      container.run(host, containerId, command);
      created = true;
      configureModel(host, spec);
      return name;
    } catch (RuntimeException failure) {
      if (created) {
        log.warn("rolling back agent {} in {}: {}", name, containerId, failure.getMessage());
        try {
          delete(host, containerId, name);
        } catch (RuntimeException cleanup) {
          failure.addSuppressed(cleanup);
        }
      }
      throw failure;
    } finally {
      if (marked) creating.remove(key);
    }
  }

  @Override
  public <T> T whileCreating(DockerHostRef host, String containerId, String name, Supplier<T> work) {
    String key = key(containerId, name);
    boolean marked = creating.add(key);
    try {
      return work.get();
    } finally {
      if (marked) creating.remove(key);
    }
  }

  /**
   * The agent's primary model, through {@code openclaw config set} — which refuses a model the
   * provider does not list — and the provider's API key into the state directory's
   * {@code .env}, the place OpenClaw documents for it.
   */
  @Override
  public void configureModel(DockerHostRef host, ProfileSpec spec) {
    String containerId = spec.containerId();
    String id = OpenClawPaths.agentId(spec.name());
    if (spec.baseUrl() != null) {
      // ponytail: a custom endpoint is a models.providers.<id> block with a model catalogue of
      // its own; write it when a self-hosted endpoint has to back an OpenClaw agent
      throw new UnsupportedOperationException(
          "a custom inference endpoint cannot be set on an OpenClaw agent from here yet");
    }
    String provider = ModelProviderRegistry.normalizeKey(spec.provider());
    if (provider != null && !provider.isBlank() && spec.model() != null && !spec.model().isBlank()) {
      container.cli(host, containerId, "config", "set",
          "agents.entries." + id + ".model.primary", provider + "/" + spec.model().trim());
    }
    if (spec.apiKey() != null) {
      String envVar = ModelProviderRegistry.envVar(provider);
      if (envVar == null) {
        throw new IllegalArgumentException("provider " + spec.provider() + " takes no API key");
      }
      writeEnv(host, containerId, envVar, spec.apiKey());
    }
  }

  /** Replaces one variable in {@code .env}, keeping every other line as it was. */
  private void writeEnv(DockerHostRef host, String containerId, String key, String value) {
    if (value.contains("\n") || value.contains("\r")) {
      throw new IllegalArgumentException("an API key cannot span lines");
    }
    String current = container.readFiles(host, containerId, List.of(OpenClawPaths.ENV_FILE))
        .get(OpenClawPaths.ENV_FILE);
    List<String> lines = new ArrayList<>();
    for (String line : current.split("\n")) {
      if (!line.isBlank() && !line.trim().startsWith(key + "=")) lines.add(line);
    }
    lines.add(key + "=" + value);
    container.writeFile(host, containerId, OpenClawPaths.ENV_FILE,
        String.join("\n", lines) + "\n", "write provider API key");
  }

  @Override
  public void setWorkingDir(DockerHostRef host, String containerId, String name, String cwd) {
    throw new UnsupportedOperationException(
        "an OpenClaw agent works in its workspace, which cannot be moved from here");
  }

  /** Idempotent: an agent already gone is not asked to be deleted again. */
  @Override
  public void delete(DockerHostRef host, String containerId, String name) {
    String id = OpenClawPaths.agentId(name);
    if (OpenClawPaths.MAIN_AGENT.equals(id)) {
      throw new IllegalArgumentException("the default agent cannot be deleted");
    }
    if (names(readConfig(host, containerId)).contains(name)) {
      container.cli(host, containerId, "agents", "delete", id, "--force", "--json");
    }
  }

  // ── documents ──────────────────────────────────────────────────────────────

  @Override
  public void updateSoul(DockerHostRef host, String containerId, String name, String soul) {
    writeDocument(host, containerId, name, "SOUL.md", soul);
  }

  @Override
  public void updateMemory(DockerHostRef host, String containerId, String name, String memory) {
    writeDocument(host, containerId, name, "MEMORY.md", memory);
  }

  private void writeDocument(
      DockerHostRef host, String containerId, String name, String file, String content) {
    container.writeFile(host, containerId, requireWorkspace(host, containerId, name) + "/" + file,
        content, "write agent document");
  }

  private String requireWorkspace(DockerHostRef host, String containerId, String name) {
    JsonNode config = readConfig(host, containerId);
    requireProfile(config, name);
    return workspace(config, name);
  }

  @Override
  public AgentProfileDto updateConfig(
      DockerHostRef host, String containerId, String name, String configYaml) {
    throw new UnsupportedOperationException(
        "openclaw.json belongs to the gateway and is read-only here — use `openclaw config set`");
  }

  // ── skills ─────────────────────────────────────────────────────────────────

  /** The agent's own skills and the container's shared ones; bundled skills are not listed. */
  private List<SkillDto> listSkills(DockerHostRef host, String containerId, String workspace) {
    String own = workspace + "/skills";
    Map<String, String> found = container.readTree(
        host, containerId, List.of(own, OpenClawPaths.SHARED_SKILLS_DIR), 2, "SKILL.md");
    Map<String, SkillDto> byName = new LinkedHashMap<>();
    found.forEach((path, body) -> {
      String dir = path.substring(0, path.lastIndexOf('/'));
      String name = dir.substring(dir.lastIndexOf('/') + 1);
      if (!OpenClawPaths.isValidName(name)) return;
      // the workspace copy wins, as it does for OpenClaw itself
      byName.putIfAbsent(name, new SkillDto(
          name, name, path.startsWith(own + "/") ? "workspace" : "shared", "",
          frontmatter(body, "description"), true));
    });
    return List.copyOf(byName.values());
  }

  /** One scalar out of a SKILL.md's YAML frontmatter; empty when there is none. */
  static String frontmatter(String body, String field) {
    if (body == null || !body.startsWith("---")) return "";
    int end = body.indexOf("\n---", 3);
    if (end < 0) return "";
    for (String line : body.substring(3, end).split("\n")) {
      if (line.startsWith(field + ":")) {
        String value = line.substring(field.length() + 1).trim();
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
            || value.startsWith("'") && value.endsWith("'"))) {
          value = value.substring(1, value.length() - 1);
        }
        return value;
      }
    }
    return "";
  }

  private Map<String, String> skillTree(
      DockerHostRef host, String containerId, String workspace, String skillName) {
    String dir = OpenClawPaths.skillDir(workspace, skillName);
    Map<String, String> files = new LinkedHashMap<>();
    container.readTree(host, containerId, List.of(dir), OpenClawPaths.MAX_SKILL_FILE_DEPTH, "*")
        .forEach((path, body) -> files.put(path.substring(dir.length() + 1), body));
    if (!files.containsKey("SKILL.md")) {
      throw new NoSuchElementException("unknown skill: " + skillName);
    }
    return files;
  }

  @Override
  public SkillContentDto readSkillContent(
      DockerHostRef host, String containerId, String profileName, String skillName) {
    String workspace = requireWorkspace(host, containerId, profileName);
    Map<String, String> files = skillTree(host, containerId, workspace, skillName);
    return new SkillContentDto(skillName, OpenClawPaths.skillDir(workspace, skillName) + "/SKILL.md",
        files.get("SKILL.md"), List.copyOf(files.keySet()));
  }

  @Override
  public SkillFilesDto readSkillFiles(
      DockerHostRef host, String containerId, String profileName, String skillName) {
    String workspace = requireWorkspace(host, containerId, profileName);
    return new SkillFilesDto(skillTree(host, containerId, workspace, skillName), List.of());
  }

  @Override
  public AgentProfileDto installSkillFiles(
      DockerHostRef host, String containerId, String profileName, String skillName,
      Map<String, String> skillFiles) {
    String workspace = requireWorkspace(host, containerId, profileName);
    // every path is checked before the first write, so a bad one writes nothing
    Map<String, String> targets = new LinkedHashMap<>();
    skillFiles.forEach((relative, body) ->
        targets.put(OpenClawPaths.skillFile(workspace, skillName, relative), body));
    targets.forEach((path, body) ->
        container.writeFile(host, containerId, path, body, "write skill file"));
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto updateSkillContent(
      DockerHostRef host, String containerId, String profileName, String skillName, String body) {
    String workspace = requireWorkspace(host, containerId, profileName);
    skillTree(host, containerId, workspace, skillName);   // 404 rather than minting a skill
    container.writeFile(host, containerId,
        OpenClawPaths.skillFile(workspace, skillName, "SKILL.md"), body, "write skill file");
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto uninstallSkill(
      DockerHostRef host, String containerId, String profileName, String skillName) {
    String workspace = requireWorkspace(host, containerId, profileName);
    container.removeTree(host, containerId, OpenClawPaths.skillDir(workspace, skillName));
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto setSkillEnabled(
      DockerHostRef host, String containerId, String profileName, String skillName, boolean enabled) {
    throw new UnsupportedOperationException(
        "an OpenClaw skill is enabled for the whole container, not per agent — remove it instead");
  }

  @Override
  public AgentProfileDto installSkill(
      DockerHostRef host, String containerId, String profileName, String skillId) {
    throw new UnsupportedOperationException(
        "installing from a skills hub is not available for OpenClaw agents — deploy a library skill");
  }

  // ── MCP servers ────────────────────────────────────────────────────────────

  static List<AgentMcpServerDto> mcpServers(JsonNode config) {
    List<AgentMcpServerDto> servers = new ArrayList<>();
    config.path("mcp").path("servers").fields().forEachRemaining(e -> {
      JsonNode server = e.getValue();
      boolean stdio = server.hasNonNull("command");
      List<String> args = new ArrayList<>();
      server.path("args").forEach(arg -> args.add(arg.asText()));
      String transport = stdio ? "stdio"
          : "streamable-http".equals(server.path("transport").asText()) ? "http" : "sse";
      servers.add(new AgentMcpServerDto(
          e.getKey(), e.getKey(), transport, true, "unknown", 0, null, null, null,
          stdio ? null : server.path("url").asText(null),
          stdio ? server.path("command").asText() : null,
          stdio ? String.join(" ", args) : null));
    });
    return servers;
  }

  /** The {@code mcp.servers.<name>} value OpenClaw stores for a definition. */
  static ObjectNode mcpJson(McpServerDefinition definition) {
    ObjectNode json = JSON.createObjectNode();
    if (definition.transport() == McpServerDefinition.Transport.STDIO) {
      json.put("command", definition.command());
      if (definition.args() != null && !definition.args().isEmpty()) {
        definition.args().forEach(json.putArray("args")::add);
      }
      if (definition.environment() != null && !definition.environment().isEmpty()) {
        definition.environment().forEach(json.putObject("env")::put);
      }
    } else {
      json.put("url", definition.url());
      json.put("transport",
          definition.transport() == McpServerDefinition.Transport.HTTP ? "streamable-http" : "sse");
      if (definition.headers() != null && !definition.headers().isEmpty()) {
        definition.headers().forEach(json.putObject("headers")::put);
      }
    }
    return json;
  }

  private void setMcp(DockerHostRef host, String containerId, McpServerDefinition definition) {
    if (Boolean.FALSE.equals(definition.enabled())) {
      throw new UnsupportedOperationException(
          "an OpenClaw MCP server cannot be kept disabled — remove it instead");
    }
    // sensitive: the JSON may carry authentication headers
    container.runSensitive(host, containerId,
        List.of("openclaw", "mcp", "set", definition.name(), mcpJson(definition).toString()),
        "write MCP configuration");
  }

  private void requireMcp(DockerHostRef host, String containerId, String serverName) {
    if (!readConfig(host, containerId).path("mcp").path("servers").has(serverName)) {
      throw new NoSuchElementException("unknown MCP server: " + serverName);
    }
  }

  @Override
  public AgentProfileDto addMcpServer(
      DockerHostRef host, String containerId, String profileName, McpServerDefinition definition) {
    setMcp(host, containerId, definition);
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto updateMcpServer(
      DockerHostRef host, String containerId, String profileName, String serverName,
      McpServerDefinition definition) {
    requireMcp(host, containerId, serverName);
    setMcp(host, containerId, definition);
    if (!serverName.equals(definition.name())) {
      container.cli(host, containerId, "mcp", "unset", serverName);
    }
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto removeMcpServer(
      DockerHostRef host, String containerId, String profileName, String serverName) {
    requireMcp(host, containerId, serverName);
    container.cli(host, containerId, "mcp", "unset", serverName);
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto setMcpServerEnabled(
      DockerHostRef host, String containerId, String profileName, String serverName, boolean enabled) {
    throw new UnsupportedOperationException(
        "an OpenClaw MCP server cannot be disabled in place — remove it instead");
  }

  @Override
  public McpTestResult testMcpServer(
      DockerHostRef host, String containerId, String profileName, String serverName) {
    throw new UnsupportedOperationException("probing an MCP server is not available for OpenClaw agents");
  }

  // ── observability ──────────────────────────────────────────────────────────

  @Override
  public List<IntegrationDto> integrations(DockerHostRef host, String containerId, String profileName) {
    return List.of();
  }

  /**
   * Every agent is reported unreadable: nothing on disk says whether a turn is in flight, and
   * "nothing is running" would be an absence of evidence presented as evidence.
   */
  @Override
  public ContainerActivityDto activity(DockerHostRef host, String containerId) {
    List<String> creatingNow = creating(containerId);
    try {
      List<String> unreadable = names(readConfig(host, containerId)).stream()
          .filter(name -> !creatingNow.contains(name)).toList();
      return new ContainerActivityDto(0, List.of(), List.of(), unreadable, creatingNow);
    } catch (ContainerNotRunningException stopped) {
      return new ContainerActivityDto(0, List.of(), List.of(), List.of(), List.of());
    }
  }

  @Override
  public AgentProfileDto pause(DockerHostRef host, String containerId, String profileName, String reason) {
    throw new UnsupportedOperationException("OpenClaw agents cannot be paused from here");
  }

  @Override
  public AgentProfileDto resume(DockerHostRef host, String containerId, String profileName) {
    throw new UnsupportedOperationException("OpenClaw agents cannot be paused from here");
  }

  /** The gateway's own log — one per container, so every profile reads the same lines. */
  @Override
  public List<LogLineDto> logs(DockerHostRef host, String containerId, String profileName, int tail) {
    OpenClawPaths.agentId(profileName);
    int lines = Math.max(1, Math.min(tail, 5000));
    String out = container.run(host, containerId, List.of("sh", "-c",
        "f=$(ls -1 \"$1\"/openclaw-*.log 2>/dev/null | sort | tail -n 1);"
            + " [ -n \"$f\" ] && tail -n \"$2\" \"$f\" || true",
        "_", OpenClawPaths.LOG_DIR, String.valueOf(lines))).stdout();
    return out.lines().map(OpenClawProfiles::logLine).filter(line -> line != null).toList();
  }

  /** One JSONL record: positional fields {@code "0"}/{@code "1"}, a {@code time}, a level. */
  static LogLineDto logLine(String line) {
    if (line.isBlank()) return null;
    try {
      JsonNode node = JSON.readTree(line);
      String message = node.has("1") ? node.path("1").asText() : node.path("0").asText();
      String source = "gateway";
      if (node.has("1")) {
        try {
          source = JSON.readTree(node.path("0").asText()).path("subsystem").asText("gateway");
        } catch (Exception notJson) {
          message = node.path("0").asText() + " " + message;
        }
      }
      long ts = 0;
      try {
        ts = OffsetDateTime.parse(node.path("time").asText()).toInstant().toEpochMilli();
      } catch (DateTimeParseException ignored) {
        // an unreadable timestamp must not cost the line
      }
      return new LogLineDto(ts, node.path("_meta").path("logLevelName").asText("INFO").toLowerCase(),
          source, message);
    } catch (Exception notJson) {
      return new LogLineDto(0, "info", "gateway", line);
    }
  }

  // ── sessions ───────────────────────────────────────────────────────────────

  private static UnsupportedOperationException noSessions() {
    // ponytail: sessions live in a per-agent SQLite file; `openclaw sessions --json` lists
    // them, and reading a transcript needs a query the CLI does not expose yet
    return new UnsupportedOperationException("sessions are not available for OpenClaw agents yet");
  }

  @Override
  public SessionPageDto listSessions(
      DockerHostRef host, String containerId, String profileName, int limit, int offset) {
    throw noSessions();
  }

  @Override
  public Map<String, Integer> sessionCounts(DockerHostRef host, String containerId, String profileName) {
    throw noSessions();
  }

  @Override
  public void exportSessions(DockerHostRef host, String containerId, Map<String, Integer> expected,
      java.io.OutputStream out) {
    throw noSessions();
  }

  @Override
  public String readSessionMessages(
      DockerHostRef host, String containerId, String profileName, String sessionId) {
    throw noSessions();
  }

  @Override
  public void deleteSession(
      DockerHostRef host, String containerId, String profileName, String sessionId) {
    throw noSessions();
  }

  // ── in-flight work ─────────────────────────────────────────────────────────

  private static String key(String containerId, String name) {
    return containerId + '/' + name;
  }

  @Override
  public List<String> creating(String containerId) {
    String prefix = containerId + '/';
    return creating.stream().filter(k -> k.startsWith(prefix))
        .map(k -> k.substring(prefix.length())).sorted().toList();
  }
}
