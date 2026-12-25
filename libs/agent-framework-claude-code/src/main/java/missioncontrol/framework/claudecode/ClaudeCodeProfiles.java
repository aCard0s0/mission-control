package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import missioncontrol.agents.api.AgentAuthDto;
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
import missioncontrol.framework.McpServerDefinition.Transport;
import missioncontrol.framework.ProfileSpec;
import missioncontrol.framework.ResourceConflictException;
import missioncontrol.framework.Secrets;
import missioncontrol.framework.SkillFolder;
import missioncontrol.framework.UpstreamUnavailableException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * A Claude Code container's agents, one {@code CLAUDE_CONFIG_DIR} each, as Mission Control
 * profiles.
 *
 * <p>Documents, settings and skills are plain files Claude Code documents, read and written as
 * such. MCP servers live in {@code .claude.json}, which Claude Code rewrites as it runs, so they
 * are read from there and written only through {@code claude mcp}.
 */
@Service
class ClaudeCodeProfiles implements AgentProfiles {

  private static final Logger log = LoggerFactory.getLogger(ClaudeCodeProfiles.class);

  /** The one provider Claude Code runs on from here. */
  static final String PROVIDER = "anthropic";

  /** What {@code claude mcp} accepts, less a leading hyphen, which it would take for an option. */
  private static final Pattern MCP_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]*");

  private static final String MCP_TEST = ClaudeCodeContainer.script("mcp-test.js");

  /** Room for {@code npx} to fetch a server it has not run before, below the exec's own limit. */
  private static final int MCP_TEST_TIMEOUT_MS = 45_000;

  /**
   * First line: where an agent with no working dir of its own starts — the rule
   * {@code claude-agent} applies. Then one agent per line.
   */
  private static final String LIST = """
      if [ -d /work ]; then echo /work; else echo /data/workspace; fi
      find "$1" -mindepth 1 -maxdepth 1 -type d | sort""";

  /** The settings file is what says an agent exists: the image already holds the directory of
   *  {@code default}. */
  private static final String CREATE = """
      mkdir -p "$(dirname "$1")" /data/workspace
      if [ -e "$1/settings.json" ]; then echo "agent already exists" >&2; exit 1; fi
      mkdir -p "$1/memory" "$1/skills" && printf '%s\\n' "$2" > "$1/settings.json\"""";

  private final Set<String> creating = ConcurrentHashMap.newKeySet();
  private final ClaudeCodeContainer container;
  private final ClaudeCodeSettings settings;
  private final ClaudeCodeSessions sessions;
  private final ClaudeCodeLogin login;
  private final ClaudeCodeRuns runs;

  ClaudeCodeProfiles(ClaudeCodeContainer container, ClaudeCodeSettings settings,
      ClaudeCodeSessions sessions, ClaudeCodeLogin login, ClaudeCodeRuns runs) {
    this.container = container;
    this.settings = settings;
    this.sessions = sessions;
    this.login = login;
    this.runs = runs;
  }

  // ── inventory ──────────────────────────────────────────────────────────────

  /** @param defaultDir where an agent without a working dir of its own starts */
  private record Inventory(String defaultDir, List<String> names) {}

  private Inventory inventory(DockerHostRef host, String containerId) {
    List<String> lines = container.run(host, containerId,
        List.of("sh", "-c", LIST, "_", ClaudeCodePaths.PROFILES_DIR)).stdout().lines().toList();
    List<String> names = new ArrayList<>();
    for (String path : lines.subList(Math.min(1, lines.size()), lines.size())) {
      String name = path.substring(path.lastIndexOf('/') + 1);
      if (!ClaudeCodePaths.isValidName(name)) continue;
      if (ClaudeCodePaths.DEFAULT_PROFILE.equals(name)) names.addFirst(name); else names.add(name);
    }
    return new Inventory(lines.isEmpty() ? "" : lines.getFirst(), names);
  }

  private Inventory require(DockerHostRef host, String containerId, String name) {
    ClaudeCodePaths.configDir(name);
    Inventory inventory = inventory(host, containerId);
    if (!inventory.names().contains(name)) {
      throw new NoSuchElementException("unknown agent profile: " + name);
    }
    return inventory;
  }

  @Override
  public List<AgentProfileDto> list(DockerHostRef host, String containerId) {
    try {
      Inventory inventory = inventory(host, containerId);
      List<String> names = inventory.names().stream()
          .filter(name -> !creating.contains(key(containerId, name))).toList();
      Map<String, AgentAuthDto> logins = login.read(host, containerId, names);
      return names.stream().map(name -> read(
          host, containerId, name, inventory.defaultDir(), logins.get(name))).toList();
    } catch (ContainerNotRunningException stopped) {
      return List.of();
    }
  }

  @Override
  public AgentProfileDto get(DockerHostRef host, String containerId, String name) {
    return read(host, containerId, name, require(host, containerId, name).defaultDir(),
        login.read(host, containerId, List.of(name)).get(name));
  }

  private AgentProfileDto read(
      DockerHostRef host, String containerId, String name, String defaultDir, AgentAuthDto auth) {
    String dir = ClaudeCodePaths.configDir(name);
    Map<String, String> files = container.readFiles(host, containerId, List.of(
        ClaudeCodePaths.settings(dir), ClaudeCodePaths.state(dir), ClaudeCodePaths.instructions(dir),
        ClaudeCodePaths.memory(dir), ClaudeCodePaths.apiKey(dir), ClaudeCodePaths.workingDir(dir)));
    // Shown, not thrown: the agent writes both files, Claude Code rewrites one as it runs, and
    // a list that failed on one of them would hide every other agent of the container. A write
    // still refuses a file it cannot read.
    ObjectNode config = ClaudeCodeSettings.JSON.createObjectNode();
    String shownConfig;
    try {
      config = parseSettings(files.get(ClaudeCodePaths.settings(dir)));
      shownConfig = ClaudeCodeSettings.redacted(config);
    } catch (IllegalStateException unreadable) {
      shownConfig = unreadable.getMessage();
    }
    List<AgentMcpServerDto> mcpServers;
    try {
      mcpServers = mcpServers(files.get(ClaudeCodePaths.state(dir)));
    } catch (IllegalStateException unreadable) {
      mcpServers = List.of();
    }
    String workingDir = files.get(ClaudeCodePaths.workingDir(dir)).trim();
    return new AgentProfileDto(
        containerId + "--" + name,
        containerId,
        name,
        ClaudeCodePaths.DEFAULT_PROFILE.equals(name) ? "Default agent" : "Agent",
        "idle",
        PROVIDER,
        // blank is the account's own default, which only a running session knows
        config.path("model").asText(""),
        Secrets.mask(files.get(ClaudeCodePaths.apiKey(dir))),
        workingDir.isEmpty() ? defaultDir : workingDir,
        files.get(ClaudeCodePaths.instructions(dir)),
        files.get(ClaudeCodePaths.memory(dir)),
        shownConfig,
        skills(host, containerId, dir, config),
        mcpServers,
        List.of(),
        GatewayDto.unknown(),
        System.currentTimeMillis(),
        auth);
  }

  private static ObjectNode parseSettings(String raw) {
    return ClaudeCodeSettings.parse(raw, "settings.json");
  }

  // ── lifecycle ──────────────────────────────────────────────────────────────

  /** {@code autoMemoryDirectory} is what makes memory the agent's: by default Claude Code
   *  keeps one per working directory, and there would be no single file to show. */
  static List<String> createCommand(String name) {
    String dir = ClaudeCodePaths.configDir(name);
    String seed = ClaudeCodeSettings.JSON.createObjectNode()
        .put("autoMemoryDirectory", ClaudeCodePaths.memoryDir(dir)).toString();
    return List.of("sh", "-c", CREATE, "_", dir, seed);
  }

  @Override
  public AgentProfileDto create(DockerHostRef host, ProfileSpec spec) {
    return get(host, spec.containerId(), createProfileBare(host, spec));
  }

  @Override
  public String createProfileBare(DockerHostRef host, ProfileSpec spec) {
    if (spec.cloneFrom() != null) {
      throw new UnsupportedOperationException("Claude Code agents cannot be cloned");
    }
    String name = spec.name();
    String containerId = spec.containerId();
    // everything that can be refused is refused before there is anything to roll back
    checkModel(spec);
    if (inventory(host, containerId).names().contains(name)) {
      throw new ResourceConflictException("agent already exists: " + name);
    }
    return whileCreating(host, containerId, name, () -> {
      container.run(host, containerId, createCommand(name));
      try {
        configureModel(host, spec);
      } catch (RuntimeException failure) {
        log.warn("rolling back agent {} in {}: {}", name, containerId, failure.getMessage());
        try {
          delete(host, containerId, name);
        } catch (RuntimeException cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      return name;
    });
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

  private static void checkModel(ProfileSpec spec) {
    if (spec.baseUrl() != null) {
      // ponytail: Claude Code needs an endpoint that speaks the Anthropic Messages API, and the
      // ones registered here are OpenAI-compatible; set ANTHROPIC_BASE_URL once one does
      throw new UnsupportedOperationException(
          "a custom inference endpoint cannot be set on a Claude Code agent");
    }
    if (spec.auxiliary() != null) {
      throw new UnsupportedOperationException(
          "a Claude Code agent has no separate auxiliary model to set");
    }
    String provider = spec.provider() == null ? "" : spec.provider().trim().toLowerCase(Locale.ROOT);
    if (!provider.isEmpty() && !"auto".equals(provider) && !PROVIDER.equals(provider)) {
      throw new IllegalArgumentException(
          "a Claude Code agent runs on the anthropic provider, not " + spec.provider());
    }
  }

  @Override
  public void configureModel(DockerHostRef host, ProfileSpec spec) {
    checkModel(spec);
    if (spec.model() != null && !spec.model().isBlank()) {
      settings.edit(host, spec.containerId(), spec.name(),
          json -> json.put("model", spec.model().trim()));
    }
    if (spec.apiKey() != null) {
      settings.writeApiKey(host, spec.containerId(), spec.name(), spec.apiKey());
    }
  }

  @Override
  public void setWorkingDir(DockerHostRef host, String containerId, String name, String cwd) {
    require(host, containerId, name);
    String dir = ClaudeCodePaths.configDir(name);
    if (cwd == null || !cwd.startsWith("/") || cwd.contains("\n")) {
      throw new IllegalArgumentException("the working dir must be an absolute path");
    }
    String found = container.run(host, containerId, List.of("sh", "-c",
        "if [ -d \"$1\" ]; then echo yes; fi", "_", cwd)).stdout();
    // claude-agent would refuse to start there, long after whoever set it has gone
    if (found.isBlank()) {
      throw new IllegalArgumentException(
          "the working dir does not exist in this container: " + cwd);
    }
    container.writeFile(
        host, containerId, ClaudeCodePaths.workingDir(dir), cwd, "write working directory");
  }

  /** The agent's own directory, history included. The workspace is shared, and stays. */
  @Override
  public void delete(DockerHostRef host, String containerId, String name) {
    String dir = ClaudeCodePaths.configDir(name);
    if (ClaudeCodePaths.DEFAULT_PROFILE.equals(name)) {
      throw new IllegalArgumentException("the default agent cannot be deleted");
    }
    container.removeTree(host, containerId, dir);
  }

  // ── documents ──────────────────────────────────────────────────────────────

  @Override
  public void updateSoul(DockerHostRef host, String containerId, String name, String soul) {
    require(host, containerId, name);
    container.writeFile(host, containerId,
        ClaudeCodePaths.instructions(ClaudeCodePaths.configDir(name)), soul, "write agent document");
  }

  @Override
  public void updateMemory(DockerHostRef host, String containerId, String name, String memory) {
    require(host, containerId, name);
    container.writeFile(host, containerId,
        ClaudeCodePaths.memory(ClaudeCodePaths.configDir(name)), memory, "write agent document");
  }

  @Override
  public AgentProfileDto updateConfig(
      DockerHostRef host, String containerId, String name, String configYaml) {
    throw new UnsupportedOperationException(
        "settings.json is read-only here — change it with /config inside the agent's session");
  }

  // ── skills ─────────────────────────────────────────────────────────────────

  private List<SkillDto> skills(
      DockerHostRef host, String containerId, String dir, JsonNode config) {
    List<SkillDto> skills = new ArrayList<>();
    container.readTree(host, containerId, List.of(ClaudeCodePaths.skills(dir)), 2, "SKILL.md")
        .forEach((path, body) -> {
          String folder = path.substring(0, path.lastIndexOf('/'));
          String name = folder.substring(folder.lastIndexOf('/') + 1);
          if (!SkillFolder.isValidName(name)) return;
          skills.add(new SkillDto(name, name, "user", "", SkillFolder.frontmatter(body, "description"),
              !"off".equals(config.path("skillOverrides").path(name).asText())));
        });
    return skills;
  }

  /** The skills directory of an agent that exists. */
  private String skillsDir(DockerHostRef host, String containerId, String profileName) {
    require(host, containerId, profileName);
    return ClaudeCodePaths.skills(ClaudeCodePaths.configDir(profileName));
  }

  @Override
  public SkillContentDto readSkillContent(
      DockerHostRef host, String containerId, String profileName, String skillName) {
    String dir = skillsDir(host, containerId, profileName);
    Map<String, String> files = SkillFolder.read(container, host, containerId, dir, skillName);
    return new SkillContentDto(skillName, SkillFolder.dir(dir, skillName) + "/SKILL.md",
        files.get("SKILL.md"), List.copyOf(files.keySet()));
  }

  @Override
  public SkillFilesDto readSkillFiles(
      DockerHostRef host, String containerId, String profileName, String skillName) {
    return new SkillFilesDto(SkillFolder.read(container, host, containerId,
        skillsDir(host, containerId, profileName), skillName), List.of());
  }

  @Override
  public AgentProfileDto installSkillFiles(
      DockerHostRef host, String containerId, String profileName, String skillName,
      Map<String, String> skillFiles) {
    SkillFolder.write(container, host, containerId,
        skillsDir(host, containerId, profileName), skillName, skillFiles);
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto updateSkillContent(
      DockerHostRef host, String containerId, String profileName, String skillName, String body) {
    String dir = skillsDir(host, containerId, profileName);
    SkillFolder.read(container, host, containerId, dir, skillName);   // 404 rather than minting a skill
    SkillFolder.write(container, host, containerId, dir, skillName,
        Collections.singletonMap("SKILL.md", body));
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto uninstallSkill(
      DockerHostRef host, String containerId, String profileName, String skillName) {
    container.removeTree(host, containerId,
        SkillFolder.dir(skillsDir(host, containerId, profileName), skillName));
    // or a skill installed again under this name would arrive switched off
    return override(host, containerId, profileName, skillName, true);
  }

  @Override
  public AgentProfileDto setSkillEnabled(
      DockerHostRef host, String containerId, String profileName, String skillName, boolean enabled) {
    SkillFolder.read(container, host, containerId,
        skillsDir(host, containerId, profileName), skillName);
    return override(host, containerId, profileName, skillName, enabled);
  }

  private AgentProfileDto override(
      DockerHostRef host, String containerId, String profileName, String skillName, boolean enabled) {
    settings.edit(host, containerId, profileName, json -> {
      if (!enabled) {
        json.withObject("/skillOverrides").put(skillName, "off");
      } else if (json.get("skillOverrides") instanceof ObjectNode overrides) {
        overrides.remove(skillName);
      }
    });
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto installSkill(
      DockerHostRef host, String containerId, String profileName, String skillId) {
    throw new UnsupportedOperationException(
        "installing from a skills hub is not available for Claude Code agents — deploy a library skill");
  }

  // ── MCP servers ────────────────────────────────────────────────────────────

  private static JsonNode servers(String state) {
    return ClaudeCodeSettings.parse(state, ".claude.json").path("mcpServers");
  }

  private static String transport(JsonNode server) {
    if (server.hasNonNull("command")) return "stdio";
    return "sse".equals(server.path("type").asText()) ? "sse" : "http";
  }

  static List<AgentMcpServerDto> mcpServers(String state) {
    List<AgentMcpServerDto> found = new ArrayList<>();
    servers(state).properties().forEach(entry -> {
      JsonNode server = entry.getValue();
      List<String> args = new ArrayList<>();
      server.path("args").forEach(arg -> args.add(arg.asText()));
      boolean stdio = server.hasNonNull("command");
      found.add(new AgentMcpServerDto(
          entry.getKey(), entry.getKey(), transport(server), true, "unknown", 0, null, null, null,
          server.path("url").asText(null), server.path("command").asText(null),
          stdio ? String.join(" ", args) : null));
    });
    return found;
  }

  /**
   * The entry Claude Code stores for a definition. Headers or environment the caller did not
   * edit come from {@code previous}, when it was the same kind of server.
   */
  static ObjectNode mcpJson(McpServerDefinition definition, JsonNode previous) {
    ObjectNode json = ClaudeCodeSettings.JSON.createObjectNode();
    json.put("type", definition.transport().wireName());
    boolean stdio = definition.transport() == Transport.STDIO;
    if (stdio) {
      json.put("command", definition.command());
      definition.args().forEach(json.putArray("args")::add);
    } else {
      json.put("url", definition.url());
    }
    String field = stdio ? "env" : "headers";
    Map<String, String> values = stdio ? definition.environment() : definition.headers();
    if (values != null) {
      if (!values.isEmpty()) new LinkedHashMap<>(values).forEach(json.putObject(field)::put);
    } else if (previous != null && previous.hasNonNull(field)) {
      json.set(field, previous.get(field));
    }
    return json;
  }

  private JsonNode servers(DockerHostRef host, String containerId, String profileName) {
    require(host, containerId, profileName);
    String path = ClaudeCodePaths.state(ClaudeCodePaths.configDir(profileName));
    return servers(container.readFiles(host, containerId, List.of(path)).get(path));
  }

  /**
   * The definition may carry authentication headers, so it goes in over stdin. {@code claude mcp}
   * takes it only as an argument, and gets it as one inside the container: that leaves it in a
   * process list for the moment the command runs, and out of the daemon's events, which are kept.
   */
  private void addJson(
      DockerHostRef host, String containerId, String profileName, String serverName, JsonNode json) {
    byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
    List<String> command = new ArrayList<>(List.of("sh", "-c",
        "json=\"$(head -c \"$1\")\"; shift; exec \"$@\" \"$json\"", "_", String.valueOf(body.length)));
    command.addAll(ClaudeCodeContainer.claude(
        profileName, "mcp", "add-json", "--scope", "user", serverName));
    container.runSensitive(host, containerId, command, body, "write MCP configuration");
  }

  private void removeServer(
      DockerHostRef host, String containerId, String profileName, String serverName) {
    container.run(host, containerId, ClaudeCodeContainer.claude(profileName,
        "mcp", "remove", "--scope", "user", serverName));
  }

  /**
   * Writes one server, replacing {@code replaced}. {@code claude mcp} has no update and refuses a
   * name it already holds, so a replacement is a remove and an add — and the old entry is put
   * back when the new one is refused. Removing a remote server also drops its stored OAuth login.
   */
  private AgentProfileDto putServer(
      DockerHostRef host, String containerId, String profileName, JsonNode servers,
      String replaced, McpServerDefinition definition) {
    if (Boolean.FALSE.equals(definition.enabled())) throw cannotDisable();
    if (!MCP_NAME.matcher(definition.name()).matches()) {
      throw new IllegalArgumentException(
          "an MCP server name may hold only letters, digits, hyphens and underscores,"
              + " and does not start with a hyphen");
    }
    JsonNode previous = servers.get(replaced);
    ObjectNode next = mcpJson(definition, previous);
    if (previous != null) removeServer(host, containerId, profileName, replaced);
    try {
      addJson(host, containerId, profileName, definition.name(), next);
    } catch (RuntimeException failure) {
      if (previous != null) {
        try {
          addJson(host, containerId, profileName, replaced, previous);
        } catch (RuntimeException restore) {
          failure.addSuppressed(restore);
          log.warn("MCP server {} of {} in {} was removed and could not be put back",
              replaced, profileName, containerId);
        }
      }
      throw failure;
    }
    return get(host, containerId, profileName);
  }

  @Override
  public AgentProfileDto addMcpServer(
      DockerHostRef host, String containerId, String profileName, McpServerDefinition definition) {
    return putServer(host, containerId, profileName,
        servers(host, containerId, profileName), definition.name(), definition);
  }

  @Override
  public AgentProfileDto updateMcpServer(
      DockerHostRef host, String containerId, String profileName, String serverName,
      McpServerDefinition definition) {
    JsonNode servers = servers(host, containerId, profileName);
    requireServer(servers, serverName);
    if (!serverName.equals(definition.name()) && servers.has(definition.name())) {
      throw new ResourceConflictException("MCP server already exists: " + definition.name());
    }
    return putServer(host, containerId, profileName, servers, serverName, definition);
  }

  private static void requireServer(JsonNode servers, String serverName) {
    if (!servers.has(serverName)) {
      throw new NoSuchElementException("unknown MCP server: " + serverName);
    }
  }

  @Override
  public AgentProfileDto removeMcpServer(
      DockerHostRef host, String containerId, String profileName, String serverName) {
    requireServer(servers(host, containerId, profileName), serverName);
    removeServer(host, containerId, profileName, serverName);
    return get(host, containerId, profileName);
  }

  /** Claude Code switches a server off per working directory, not per agent. */
  private static UnsupportedOperationException cannotDisable() {
    return new UnsupportedOperationException(
        "a Claude Code MCP server cannot be kept disabled from here — remove it instead");
  }

  @Override
  public AgentProfileDto setMcpServerEnabled(
      DockerHostRef host, String containerId, String profileName, String serverName, boolean enabled) {
    throw cannotDisable();
  }

  @Override
  public McpTestResult testMcpServer(
      DockerHostRef host, String containerId, String profileName, String serverName) {
    requireServer(servers(host, containerId, profileName), serverName);
    long checkedAt = System.currentTimeMillis();
    JsonNode answer;
    try {
      answer = ClaudeCodeSettings.JSON.readTree(container.run(host, containerId, List.of(
          "node", "-e", MCP_TEST, "--", ClaudeCodePaths.state(ClaudeCodePaths.configDir(profileName)),
          serverName, String.valueOf(MCP_TEST_TIMEOUT_MS))).stdout());
    } catch (IOException e) {
      throw new UpstreamUnavailableException("the MCP test answered with something that is not JSON", e);
    }
    if (answer.hasNonNull("error")) {
      return new McpTestResult(serverName, "error", 0, null, answer.path("error").asText(), checkedAt);
    }
    List<String> tools = new ArrayList<>();
    answer.path("tools").forEach(tool -> tools.add(tool.asText()));
    return new McpTestResult(serverName, "connected", tools.size(), tools,
        answer.path("latencyMs").asLong(), null, checkedAt);
  }

  // ── observability ──────────────────────────────────────────────────────────

  @Override
  public List<IntegrationDto> integrations(DockerHostRef host, String containerId, String profileName) {
    return List.of();
  }

  /** What Claude Code itself lists as working; an agent it cannot answer for is unreadable. */
  @Override
  public ContainerActivityDto activity(DockerHostRef host, String containerId) {
    List<String> creatingNow = creating(containerId);
    List<String> busy = new ArrayList<>();
    List<String> unreadable = new ArrayList<>();
    int active = 0;
    try {
      for (String name : inventory(host, containerId).names()) {
        if (creatingNow.contains(name)) continue;
        try {
          // the larger of the two, since a headless run may be listed as a session as well
          int running = Math.max(
              busySessions(container.run(host, containerId,
                  ClaudeCodeContainer.claude(name, "agents", "--json")).stdout()),
              (int) runs.list(host, containerId, name, Integer.MAX_VALUE).stream()
                  .filter(run -> !run.status().ended()).count());
          active += running;
          if (running > 0) busy.add(name);
        } catch (ContainerNotRunningException stopped) {
          throw stopped;
        } catch (IOException | RuntimeException failed) {
          log.debug("activity of {} in {} is unreadable: {}", name, containerId, failed.getMessage());
          unreadable.add(name);
        }
      }
      return new ContainerActivityDto(active, busy, List.of(), unreadable, creatingNow);
    } catch (ContainerNotRunningException stopped) {
      return new ContainerActivityDto(0, List.of(), List.of(), List.of(), List.of());
    }
  }

  /** Sessions in the middle of a turn; one waiting at its prompt loses nothing to a stop. */
  static int busySessions(String json) throws IOException {
    JsonNode sessions = ClaudeCodeSettings.JSON.readTree(json);
    if (!sessions.isArray()) throw new IOException("not a session list");
    int busy = 0;
    for (JsonNode session : sessions) {
      if (!"idle".equals(session.path("status").asText())) busy++;
    }
    return busy;
  }

  private static UnsupportedOperationException cannotPause() {
    return new UnsupportedOperationException("Claude Code agents cannot be paused from here");
  }

  @Override
  public AgentProfileDto pause(DockerHostRef host, String containerId, String profileName, String reason) {
    throw cannotPause();
  }

  @Override
  public AgentProfileDto resume(DockerHostRef host, String containerId, String profileName) {
    throw cannotPause();
  }

  @Override
  public List<LogLineDto> logs(DockerHostRef host, String containerId, String profileName, int tail) {
    return runs.logs(host, containerId, profileName, Math.clamp(tail, 1, 500));
  }

  // ── sessions ───────────────────────────────────────────────────────────────

  @Override
  public SessionPageDto listSessions(
      DockerHostRef host, String containerId, String profileName, int limit, int offset) {
    return sessions.list(host, containerId, profileName, limit, offset);
  }

  @Override
  public Map<String, Integer> sessionCounts(DockerHostRef host, String containerId, String profileName) {
    List<String> names = profileName == null
        ? inventory(host, containerId).names() : List.of(profileName);
    Map<String, Integer> counts = new LinkedHashMap<>();
    for (String name : names) counts.put(name, sessions.count(host, containerId, name));
    return counts;
  }

  @Override
  public void exportSessions(DockerHostRef host, String containerId, Map<String, Integer> expected,
      OutputStream out) throws IOException {
    sessions.export(host, containerId, expected, out);
  }

  @Override
  public String readSessionMessages(
      DockerHostRef host, String containerId, String profileName, String sessionId) {
    return sessions.readMessages(host, containerId, profileName, sessionId);
  }

  @Override
  public void deleteSession(
      DockerHostRef host, String containerId, String profileName, String sessionId) {
    throw new UnsupportedOperationException("Claude Code sessions are read-only here");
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
