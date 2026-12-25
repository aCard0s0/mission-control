package missioncontrol.framework.hermes;

import missioncontrol.framework.McpServerDefinition;

import static missioncontrol.framework.ProfileSpec.blankToNull;

import missioncontrol.agents.api.AgentMcpServerDto;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.framework.ContainerExec.ExecResult;
import missioncontrol.framework.DockerHostRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The {@code mcp_servers} block of a profile's {@code config.yaml}, plus the probe
 * results the dashboard shows beside each entry.
 *
 * <p>Split out of {@link HermesProfiles} because of the cache: a handshake costs a
 * container exec, so a listing reports the last probe rather than re-running one. That
 * cache is only correct while it is invalidated by the same code that edits the config,
 * which is why both halves live here.
 *
 * <p>The cache is also bounded by {@link #PROBE_TTL_MS}, because nothing guarantees the
 * key a probe was filed under is ever visited again: a profile can be deleted, a container
 * can be removed with {@code docker rm}, a host can be dropped from the dashboard. The
 * explicit evictions ({@link #evictProfile}, {@link #onContainerReplaced}) cover the paths
 * that do run through Mission Control; the TTL covers the rest.
 */
@Component
class HermesProfileMcp {

  private static final Pattern ANSI = Pattern.compile("\\u001B\\[[;\\d]*m");
  private static final Pattern TOOL_COUNT = Pattern.compile("(?i)\\b(\\d+)\\s+tools?\\b");
  private static final Pattern DISCOVERED_TOOL_COUNT =
      Pattern.compile("(?i)tools discovered:\\s*(\\d+)");
  private static final Pattern TOOL_ROW = Pattern.compile("(?m)^ {4}([^\\s:]+)(?: .*)?$");
  private static final Pattern MCP_CONNECTED = Pattern.compile("(?m)^\\s*[✓✔]\\s+Connected \\(");

  /** As in {@code HostService}: a reachability probe is evidence for about this long. */
  private static final long PROBE_TTL_MS = 10_000;

  private record CacheKey(DockerHostRef host, String containerId, String profileName, String serverName) {}

  /** A probe, the definition it was taken against, and when it was filed — {@code at} is
   *  stamped on caching rather than read from {@code result.checkedAt()} so a slow
   *  handshake does not produce an entry that is already expired. */
  private record CachedProbe(String fingerprint, McpTestResult result, long at) {}

  /** One {@code mcp_servers} entry, as both the listing and the probe need to read it. */
  private record Entry(
      boolean enabled, String transport, String endpoint, String command, String args, int tools) {

    String fingerprint() {
      return Integer.toHexString(Objects.hash(transport, endpoint, command, args, enabled));
    }
  }

  private final HermesContainerFiles files;
  private final HermesConfigEditor config;
  private final LongSupplier clock;
  private final ConcurrentMap<CacheKey, CachedProbe> probeCache = new ConcurrentHashMap<>();

  // @Autowired is load-bearing: the test seam below makes this a multi-constructor bean, and
  // Spring then looks for a no-arg constructor instead of choosing one.
  @Autowired
  HermesProfileMcp(HermesContainerFiles files, HermesConfigEditor config) {
    this(files, config, System::currentTimeMillis);
  }

  HermesProfileMcp(HermesContainerFiles files, HermesConfigEditor config, LongSupplier clock) {
    this.files = files;
    this.config = config;
    this.clock = clock;
  }

  // ── config edits ───────────────────────────────────────────────────────────

  void add(DockerHostRef host, String containerId, String profileName,
      McpServerDefinition definition) {
    rewriteConfig(host, containerId, profileName, List.of(definition.name()),
        (yaml, path) -> config.addMcpServer(yaml, path, definition));
  }

  /** Updates (and optionally renames) an existing MCP entry with a single
   * atomic config-file replacement. A rename collision is rejected before any
   * container write, so the original definition is never lost. */
  void update(
      DockerHostRef host, String containerId, String profileName, String serverName,
      McpServerDefinition definition) {
    String currentName = config.serverName(serverName);
    rewriteConfig(host, containerId, profileName, List.of(currentName, definition.name()),
        (yaml, path) -> config.updateMcpServer(yaml, path, currentName, definition));
  }

  /** Toggles only {@code enabled}; URL, command, args, headers, tool filters,
   * and any keys unknown to Mission Control are retained in the YAML data model. */
  void setEnabled(
      DockerHostRef host, String containerId, String profileName, String serverName, boolean enabled) {
    String name = config.serverName(serverName);
    rewriteConfig(host, containerId, profileName, List.of(name),
        (yaml, path) -> config.setMcpServerEnabled(yaml, path, name, enabled));
  }

  void remove(DockerHostRef host, String containerId, String profileName, String serverName) {
    String name = config.serverName(serverName);
    rewriteConfig(host, containerId, profileName, List.of(name),
        (yaml, path) -> config.removeMcpServer(yaml, path, name));
  }

  /** The one shape every edit takes: read, rewrite, drop the stale probes, write atomically.
   *  The cache is cleared before the write so a concurrent listing cannot re-cache a probe
   *  taken against the definition that is being replaced.
   *
   *  <p>Serialized because the read and the write are separate execs: another edit landing
   *  between them is discarded by this one, silently and with both requests reporting success. */
  private void rewriteConfig(
      DockerHostRef host, String containerId, String profileName, List<String> invalidate,
      ConfigRewrite rewrite) {
    files.serialized(containerId, profileName, () -> {
      String configPath = files.requireProfileDir(host, containerId, profileName) + "/config.yaml";
      String configYaml = files.readFile(host, containerId, configPath);
      String updated = rewrite.apply(configYaml, configPath);
      for (String name : invalidate) {
        probeCache.remove(new CacheKey(host, containerId, profileName, name));
      }
      files.writeFileAtomically(host, containerId, configPath, updated);
    });
  }

  @FunctionalInterface
  private interface ConfigRewrite {
    String apply(String configYaml, String configPath);
  }

  // ── eviction ───────────────────────────────────────────────────────────────

  /** Drops every probe filed against a profile that no longer exists. Called after the
   *  delete succeeds: while the profile is still there, so are its probes. */
  void evictProfile(DockerHostRef host, String containerId, String profileName) {
    probeCache.keySet().removeIf(key -> Objects.equals(key.host(), host)
        && Objects.equals(key.containerId(), containerId)
        && Objects.equals(key.profileName(), profileName));
  }

  /**
   * Drops every probe filed against the replaced container. The old id is matched on its
   * own — Docker container ids are globally unique, so {@code hostId} adds nothing here
   * and this cache needs no host lookup to use it.
   *
   * <p>The probes are dropped rather than moved to the new id: they are evidence that a
   * server was reachable from the container that no longer exists. Whether the replacement
   * can reach it is unproven until something probes it.
   *
   * <p>Listeners run inside the remap transaction, and this one cannot roll back with it —
   * but dropping a probe only costs a badge that reads "unknown" until the next test, and
   * the retry re-runs the same eviction harmlessly.
   *
   * @return 0 — this is a cache, so it moves no dashboard rows for the update log to count
   */
  int onContainerReplaced(String hostId, String oldContainerId, String newContainerId) {
    probeCache.keySet().removeIf(key -> Objects.equals(key.containerId(), oldContainerId));
    return 0;
  }

  /**
   * Files a probe, first dropping everything the TTL has expired.
   *
   * <p>Sweeping on write is what bounds the map. {@link #validCache} expires an entry when
   * it is read, but an entry whose profile, container, or host is gone is never read again —
   * nothing lists it — so the read path alone would never reach it. After a write, the map
   * holds only what was probed in the last {@link #PROBE_TTL_MS}; between writes it cannot
   * grow, because this is the only place anything is added.
   *
   * <p>The sweep is O(size) per write, which is affordable because a write is one explicit
   * {@code POST …/test} — a person clicking one server — and each entry is a handful of
   * fields.
   */
  private void cache(CacheKey key, Entry entry, McpTestResult result) {
    long now = clock.getAsLong();
    probeCache.values().removeIf(cached -> now - cached.at() >= PROBE_TTL_MS);
    probeCache.put(key, new CachedProbe(entry.fingerprint(), result, now));
  }

  /**
   * How many probes are cached right now.
   *
   * <p>Exists for the test that pins the bound. Eviction is otherwise unobservable from
   * outside: a listing reports "unknown" whether the entry was swept, expired on read, or
   * never taken, so nothing else can tell a bounded map from one that only ever grows.
   */
  int cachedProbeCount() {
    return probeCache.size();
  }

  // ── listing ────────────────────────────────────────────────────────────────

  List<AgentMcpServerDto> list(
      DockerHostRef host, String containerId, String profileName, Map<?, ?> configMap) {
    Object mcpServers = configMap == null ? null : configMap.get("mcp_servers");
    if (!(mcpServers instanceof Map<?, ?> serversMap)) return List.of();
    List<AgentMcpServerDto> result = new ArrayList<>();
    for (Map.Entry<?, ?> e : serversMap.entrySet()) {
      String name = YamlValues.stringValue(e.getKey());
      if (name.isBlank()) continue;
      if (!(e.getValue() instanceof Map<?, ?> server)) continue;
      Entry entry = readEntry(server);
      CachedProbe cached = validCache(new CacheKey(host, containerId, profileName, name), entry);

      String status = !entry.enabled() ? "disabled"
          : cached == null ? "unknown" : cached.result().status();
      result.add(new AgentMcpServerDto(
          name, name, entry.transport(), entry.enabled(), status,
          cached == null ? entry.tools() : cached.result().tools(),
          cached == null ? null : cached.result().latencyMs(),
          cached == null ? null : cached.result().error(),
          cached == null ? null : cached.result().checkedAt(),
          blankToNull(entry.endpoint()), blankToNull(entry.command()), blankToNull(entry.args())));
    }
    return result;
  }

  /**
   * The cached probe for this entry, dropping one taken against a since-edited definition
   * or one the TTL has expired.
   *
   * <p>An expired entry means the badge reads "unknown" rather than re-probing, because
   * {@link #list} is the listing path: a read-through probe here would cost one container
   * exec per configured server on every page load. "Unknown" is the honest answer — a
   * reachability check from ten seconds ago is not evidence that the server is up now.
   */
  private CachedProbe validCache(CacheKey key, Entry entry) {
    CachedProbe cached = probeCache.get(key);
    if (cached == null) {
      return null;
    }
    if (!cached.fingerprint().equals(entry.fingerprint())
        || clock.getAsLong() - cached.at() >= PROBE_TTL_MS) {
      probeCache.remove(key, cached);
      return null;
    }
    return cached;
  }

  private static Entry readEntry(Map<?, ?> server) {
    boolean enabled = !"false".equalsIgnoreCase(YamlValues.stringValue(server.get("enabled")));
    String configuredTransport =
        YamlValues.stringValue(server.get("transport")).toLowerCase(Locale.ROOT);
    String transport = server.containsKey("command") ? "stdio"
        : ("sse".equals(configuredTransport) ? "sse" : "http");
    int tools = 0;
    if (server.get("tools") instanceof Map<?, ?> toolsMap
        && toolsMap.get("include") instanceof List<?> include) {
      tools = (int) include.stream().filter(x -> !YamlValues.stringValue(x).isBlank()).count();
    }
    return new Entry(enabled, transport,
        YamlValues.stringValue(server.get("url")),
        YamlValues.stringValue(server.get("command")),
        YamlValues.joinArgs(server.get("args")),
        tools);
  }


  // ── probing ────────────────────────────────────────────────────────────────

  /** Probes a single MCP server with Hermes' own MCP initialize handshake. */
  McpTestResult test(DockerHostRef host, String containerId, String profileName, String serverName) {
    if (serverName == null || serverName.isBlank()) {
      throw new IllegalArgumentException("missing server name");
    }
    long checkedAt = clock.getAsLong();
    Map<?, ?> configMap = YamlValues.parseMap(
        files.readFile(host, containerId, ProfilePaths.configFile(profileName)));
    if (!(configMap.get("mcp_servers") instanceof Map<?, ?> servers)
        || !(servers.get(serverName) instanceof Map<?, ?> server)) {
      return new McpTestResult(serverName, "error", 0, null, "server not found in config.yaml", checkedAt);
    }

    Entry entry = readEntry(server);
    CacheKey cacheKey = new CacheKey(host, containerId, profileName, serverName);
    if (!entry.enabled()) {
      McpTestResult disabled =
          new McpTestResult(serverName, "disabled", entry.tools(), null, null, checkedAt);
      cache(cacheKey, entry, disabled);
      return disabled;
    }

    long start = System.nanoTime();
    List<String> probeCommand = ProfilePaths.hermesCli(profileName, "mcp", "test", serverName);
    ExecResult probe = files.exec(host, containerId, probeCommand, false);
    long latencyMs = (System.nanoTime() - start) / 1_000_000L;
    String probeOutput = probe.stdout() + "\n" + probe.stderr();
    int discoveredTools = Math.max(entry.tools(), parseToolCount(probeOutput));

    McpTestResult result = probe.exitCode() == 0 && mcpProbeSucceeded(probeOutput)
        ? new McpTestResult(serverName, "connected", discoveredTools, parseToolNames(probeOutput),
            latencyMs, null, checkedAt)
        : new McpTestResult(serverName, "error", discoveredTools, null,
            scrub(probeError(probe.stdout(), probe.stderr()), server), checkedAt);
    cache(cacheKey, entry, result);
    return result;
  }

  static int parseToolCount(String output) {
    String text = output == null ? "" : output;
    Matcher matcher = TOOL_COUNT.matcher(text);
    int count = 0;
    while (matcher.find()) count = Math.max(count, Integer.parseInt(matcher.group(1)));
    matcher = DISCOVERED_TOOL_COUNT.matcher(text);
    while (matcher.find()) count = Math.max(count, Integer.parseInt(matcher.group(1)));
    return count;
  }

  /** The table under "Tools discovered", one indented {@code name  description} per line. Empty
   *  when hermes prints it some other way: the count is what a caller relies on. */
  static List<String> parseToolNames(String output) {
    String clean = ANSI.matcher(output == null ? "" : output).replaceAll("");
    Matcher header = DISCOVERED_TOOL_COUNT.matcher(clean);
    if (!header.find()) return List.of();
    return TOOL_ROW.matcher(clean.substring(header.end())).results()
        .map(row -> row.group(1)).toList();
  }

  static boolean mcpProbeSucceeded(String output) {
    String clean = ANSI.matcher(output == null ? "" : output).replaceAll("");
    return MCP_CONNECTED.matcher(clean).find();
  }

  /**
   * The probe's error line without the server's own header and environment values. Hermes
   * chooses what a failed handshake prints, and a line quoting the request it sent would put a
   * credential into a result that is cached, listed and shown. For {@code Bearer abc} the token
   * alone is taken out too, since that is the part a client library is likeliest to quote.
   */
  static String scrub(String detail, Map<?, ?> server) {
    String clean = detail;
    for (String key : List.of("headers", "env")) {
      if (!(server.get(key) instanceof Map<?, ?> values)) continue;
      for (Object value : values.values()) {
        String text = YamlValues.stringValue(value).trim();
        String last = text.substring(text.lastIndexOf(' ') + 1);
        // a value this short is a flag or a port, and blanking it would eat ordinary words
        if (text.length() >= 8) clean = clean.replace(text, "...");
        if (last.length() >= 8) clean = clean.replace(last, "...");
      }
    }
    return clean;
  }

  private static String probeError(String stdout, String stderr) {
    String text = stderr == null || stderr.isBlank() ? stdout : stderr;
    String clean = ANSI.matcher(text == null ? "" : text).replaceAll("").trim();
    if (clean.isBlank()) return "MCP handshake failed";
    String[] lines = clean.split("\\R");
    String detail = lines[lines.length - 1].trim();
    if (detail.length() > 300) detail = detail.substring(0, 300);
    return detail.isBlank() ? "MCP handshake failed" : detail;
  }
}
