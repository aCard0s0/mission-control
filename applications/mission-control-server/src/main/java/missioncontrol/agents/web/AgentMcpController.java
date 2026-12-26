package missioncontrol.agents.web;

import missioncontrol.agents.AgentLifecycle;
import missioncontrol.agents.AgentMcpCatalogService;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.agents.api.AddMcpServerRequest;
import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.agents.api.ConnectCatalogMcpRequest;
import missioncontrol.agents.api.McpCredentialRef;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.audit.AuditLog;
import missioncontrol.audit.Audited;
import missioncontrol.audit.McpExecSwitch;
import missioncontrol.credentials.CredentialService;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.hosts.HostService;
import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import jakarta.validation.constraints.NotNull;

/**
 * An agent's MCP servers.
 *
 * <p>Two kinds live side by side in one {@code config.yaml}: definitions the operator wrote
 * here, and copies linked to the global catalog. The write endpoints below assert the target
 * is custom before touching it, so a catalog-linked entry can only change by syncing.
 *
 * <p>Every change names its server for the audit log before anything can refuse it, and names
 * nothing else: an address, a header and an argument may each hold a secret.
 */
@RestController
@RequestMapping("/api/agents/{hostId}/{containerId}/{name}/mcp")
class AgentMcpController {

  private final AgentProfiles profiles;
  private final AgentMcpCatalogService mcpCatalog;
  private final AgentLifecycle lifecycle;
  private final HostService hosts;
  private final CredentialService credentials;
  private final McpExecSwitch exec;

  AgentMcpController(
      AgentProfiles profiles,
      AgentMcpCatalogService mcpCatalog,
      AgentLifecycle lifecycle,
      HostService hosts,
      CredentialService credentials,
      McpExecSwitch exec) {
    this.credentials = credentials;
    this.exec = exec;
    this.profiles = profiles;
    this.mcpCatalog = mcpCatalog;
    this.lifecycle = lifecycle;
    this.hosts = hosts;
  }

  @Audited
  @PostMapping
  public AgentProfileDto add(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @Valid @RequestBody AddMcpServerRequest request) {
    AuditLog.detail(request.name());
    DockerHostRef host = hosts.requireConnected(hostId);
    mcpCatalog.assertCustom(host, containerId, name, request.name());
    return profiles.addMcpServer(
        host, containerId, name, McpServerDefinition.from(resolved(request, false)));
  }

  /**
   * The same request with its credential references turned into values, here rather than in a
   * framework library so that a secret is opened only where it is about to be written.
   *
   * @param replacing an update, where headers left out mean "keep what is there". Filling one
   *                  from a credential replaces them all, so that is asked for rather than guessed
   */
  private AddMcpServerRequest resolved(AddMcpServerRequest request, boolean replacing) {
    if (request.credentials() == null || request.credentials().isEmpty()) return request;
    // the caller may not read the value, and picks the address it is sent to
    exec.require("connecting a server with a saved credential");
    boolean stdio = "stdio".equalsIgnoreCase(request.transport().trim());
    Map<String, String> given = stdio ? request.environment() : request.headers();
    String field = stdio ? "environment" : "headers";
    if (replacing && given == null) {
      throw new IllegalArgumentException("send `" + field + "` along with `credentials`: together"
          + " they replace what the server has now ({} when there is nothing else to keep)");
    }
    Map<String, String> values = stdio
        ? new LinkedHashMap<>() : new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    if (given != null) values.putAll(given);
    for (McpCredentialRef ref : request.credentials()) {
      if (ref == null) throw new IllegalArgumentException("credentials must not hold null");
      String prefix = ref.prefix() == null ? "" : ref.prefix();
      String value = prefix + credentials.valueFor(ref.credentialId(), ref.key());
      if (values.putIfAbsent(ref.name().trim(), value) != null) {
        throw new IllegalArgumentException(ref.name() + " is given more than once");
      }
    }
    return new AddMcpServerRequest(request.name(), request.transport(), request.url(),
        request.command(), request.args(), request.enabled(),
        stdio ? request.headers() : values, stdio ? values : request.environment());
  }

  /** Replaces a custom MCP definition in one config write. The body name may
   * differ from {@code serverName}, in which case this is an atomic rename. */
  @Audited
  @PutMapping("/{serverName}")
  public AgentProfileDto update(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName,
      @Valid @RequestBody AddMcpServerRequest request) {
    AuditLog.detail(request.name().equals(serverName) ? serverName : serverName + " → " + request.name());
    DockerHostRef host = hosts.requireConnected(hostId);
    mcpCatalog.assertCustom(host, containerId, name, serverName);
    return profiles.updateMcpServer(
        host, containerId, name, serverName, McpServerDefinition.from(resolved(request, true)));
  }

  /** Disconnect/reconnect is deliberately separate from permanent deletion so
   * every transport-specific setting remains available for a later reconnect. */
  @Audited
  @PutMapping("/{serverName}/enabled")
  public AgentProfileDto setEnabled(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName,
      @Valid @RequestBody SetMcpServerEnabledRequest request) {
    AuditLog.detail(serverName + (request.enabled() ? " on" : " off"));
    return profiles.setMcpServerEnabled(
        hosts.requireConnected(hostId), containerId, name, serverName, request.enabled());
  }

  /** Permanently forgets the saved definition. Use the enabled endpoint for a
   * non-destructive disconnect. */
  @Audited
  @DeleteMapping("/{serverName}")
  public AgentProfileDto remove(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName) {
    AuditLog.detail(serverName);
    return lifecycle.removeMcpServer(
        hosts.requireConnected(hostId), containerId, name, serverName);
  }

  @Audited
  @PostMapping("/catalog")
  public AgentProfileDto connectCatalog(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @Valid @RequestBody ConnectCatalogMcpRequest request) {
    AuditLog.detail(request.alias());
    return mcpCatalog.connect(hosts.requireConnected(hostId), containerId, name, request);
  }

  @Audited
  @PostMapping("/{serverName}/sync")
  public AgentProfileDto syncCatalog(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName) {
    AuditLog.detail(serverName);
    return mcpCatalog.sync(hosts.requireConnected(hostId), containerId, name, serverName);
  }

  @Audited
  @DeleteMapping("/{serverName}/link")
  public AgentProfileDto unlinkCatalog(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName) {
    AuditLog.detail(serverName);
    return mcpCatalog.unlink(hosts.requireConnected(hostId), containerId, name, serverName);
  }

  @PostMapping("/{serverName}/test")
  public McpTestResult test(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName) {
    return profiles.testMcpServer(hosts.requireConnected(hostId), containerId, name, serverName);
  }

  /** Enables or disables an MCP definition without removing its connection details. */
  public record SetMcpServerEnabledRequest(@NotNull Boolean enabled) {
  }
}
