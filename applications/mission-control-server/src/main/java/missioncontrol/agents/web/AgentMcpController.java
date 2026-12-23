package missioncontrol.agents.web;

import missioncontrol.agents.AgentLifecycle;
import missioncontrol.agents.AgentMcpCatalogService;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.agents.api.AddMcpServerRequest;
import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.agents.api.ConnectCatalogMcpRequest;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.hosts.HostService;
import jakarta.validation.Valid;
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
 */
@RestController
@RequestMapping("/api/agents/{hostId}/{containerId}/{name}/mcp")
class AgentMcpController {

  private final AgentProfiles profiles;
  private final AgentMcpCatalogService mcpCatalog;
  private final AgentLifecycle lifecycle;
  private final HostService hosts;

  AgentMcpController(
      AgentProfiles profiles,
      AgentMcpCatalogService mcpCatalog,
      AgentLifecycle lifecycle,
      HostService hosts) {
    this.profiles = profiles;
    this.mcpCatalog = mcpCatalog;
    this.lifecycle = lifecycle;
    this.hosts = hosts;
  }

  @PostMapping
  public AgentProfileDto add(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @Valid @RequestBody AddMcpServerRequest request) {
    DockerHostRef host = hosts.requireConnected(hostId);
    mcpCatalog.assertCustom(host, containerId, name, request.name());
    return profiles.addMcpServer(host, containerId, name, McpServerDefinition.from(request));
  }

  /** Replaces a custom MCP definition in one config write. The body name may
   * differ from {@code serverName}, in which case this is an atomic rename. */
  @PutMapping("/{serverName}")
  public AgentProfileDto update(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName,
      @Valid @RequestBody AddMcpServerRequest request) {
    DockerHostRef host = hosts.requireConnected(hostId);
    mcpCatalog.assertCustom(host, containerId, name, serverName);
    return profiles.updateMcpServer(
        host, containerId, name, serverName, McpServerDefinition.from(request));
  }

  /** Disconnect/reconnect is deliberately separate from permanent deletion so
   * every transport-specific setting remains available for a later reconnect. */
  @PutMapping("/{serverName}/enabled")
  public AgentProfileDto setEnabled(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName,
      @Valid @RequestBody SetMcpServerEnabledRequest request) {
    return profiles.setMcpServerEnabled(
        hosts.requireConnected(hostId), containerId, name, serverName, request.enabled());
  }

  /** Permanently forgets the saved definition. Use the enabled endpoint for a
   * non-destructive disconnect. */
  @DeleteMapping("/{serverName}")
  public AgentProfileDto remove(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName) {
    return lifecycle.removeMcpServer(
        hosts.requireConnected(hostId), containerId, name, serverName);
  }

  @PostMapping("/catalog")
  public AgentProfileDto connectCatalog(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @Valid @RequestBody ConnectCatalogMcpRequest request) {
    return mcpCatalog.connect(hosts.requireConnected(hostId), containerId, name, request);
  }

  @PostMapping("/{serverName}/sync")
  public AgentProfileDto syncCatalog(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName) {
    return mcpCatalog.sync(hosts.requireConnected(hostId), containerId, name, serverName);
  }

  @DeleteMapping("/{serverName}/link")
  public AgentProfileDto unlinkCatalog(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String serverName) {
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
