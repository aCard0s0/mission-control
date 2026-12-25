package missioncontrol.agents.web;

import jakarta.validation.Valid;
import java.util.List;
import missioncontrol.agents.RoutedRuns;
import missioncontrol.agents.api.RunDto;
import missioncontrol.agents.api.RunRequest;
import missioncontrol.agents.api.RunSettingsDto;
import missioncontrol.audit.AuditLog;
import missioncontrol.audit.Audited;
import missioncontrol.audit.McpExecSwitch;
import missioncontrol.framework.AgentRuns;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.hosts.HostService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Headless runs of an agent, and what they may do unless told otherwise. */
@RestController
@RequestMapping("/api/agents/{hostId}/{containerId}/{name}")
class AgentRunsController {

  private static final int MAX_LISTED = 200;

  private final RoutedRuns runs;
  private final HostService hosts;
  private final McpExecSwitch exec;

  AgentRunsController(RoutedRuns runs, HostService hosts, McpExecSwitch exec) {
    this.runs = runs;
    this.hosts = hosts;
    this.exec = exec;
  }

  record Started(String runId, RunDto.Status status) {}

  @Audited
  @PostMapping("/runs")
  @ResponseStatus(HttpStatus.ACCEPTED)
  Started start(@PathVariable String hostId, @PathVariable String containerId,
      @PathVariable String name, @Valid @RequestBody RunRequest request) {
    DockerHostRef host = hosts.requireConnected(hostId);
    AgentRuns agent = runs.of(host, containerId);
    agent.check(request);
    exec.require(AgentRuns.WIDENING,
        () -> agent.widens(request, agent.settings(host, containerId, name)));
    String runId = AgentRuns.newRunId();
    AuditLog.detail("run " + runId);
    return new Started(runId, agent.start(host, containerId, name, runId, request).status());
  }

  @GetMapping("/runs")
  List<RunDto> list(@PathVariable String hostId, @PathVariable String containerId,
      @PathVariable String name, @RequestParam(defaultValue = "20") int limit) {
    if (limit < 1 || limit > MAX_LISTED) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_LISTED);
    }
    DockerHostRef host = hosts.requireConnected(hostId);
    return runs.of(host, containerId).list(host, containerId, name, limit);
  }

  @GetMapping("/runs/{runId}")
  RunDto get(@PathVariable String hostId, @PathVariable String containerId,
      @PathVariable String name, @PathVariable String runId) {
    DockerHostRef host = hosts.requireConnected(hostId);
    return runs.of(host, containerId).get(host, containerId, name, runId);
  }

  @Audited
  @PostMapping("/runs/{runId}/cancel")
  RunDto cancel(@PathVariable String hostId, @PathVariable String containerId,
      @PathVariable String name, @PathVariable String runId) {
    AuditLog.detail("run " + runId);
    DockerHostRef host = hosts.requireConnected(hostId);
    return runs.of(host, containerId).cancel(host, containerId, name, runId);
  }

  @GetMapping("/run-settings")
  RunSettingsDto settings(@PathVariable String hostId, @PathVariable String containerId,
      @PathVariable String name) {
    DockerHostRef host = hosts.requireConnected(hostId);
    return runs.of(host, containerId).settings(host, containerId, name);
  }

  @Audited(needsMcpExec = true)
  @PutMapping("/run-settings")
  RunSettingsDto saveSettings(@PathVariable String hostId, @PathVariable String containerId,
      @PathVariable String name, @Valid @RequestBody RunSettingsDto request) {
    DockerHostRef host = hosts.requireConnected(hostId);
    return runs.of(host, containerId).saveSettings(host, containerId, name, request);
  }
}
