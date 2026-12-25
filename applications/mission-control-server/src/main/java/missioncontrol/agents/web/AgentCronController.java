package missioncontrol.agents.web;

import missioncontrol.audit.Audited;
import missioncontrol.framework.AgentCron;
import missioncontrol.agents.api.CreateCronJobRequest;
import missioncontrol.agents.api.CronJobsDto;
import missioncontrol.agents.api.UpdateCronJobRequest;
import missioncontrol.hosts.HostService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A profile's scheduled jobs. Every mutation answers with the whole schedule as hermes now
 * holds it, so the dashboard never has to guess what a create or an edit produced — the id,
 * the parsed schedule and the next run are all hermes' to decide.
 */
@RestController
@RequestMapping("/api/agents/{hostId}/{containerId}/{name}/cron")
class AgentCronController {

  private final AgentCron cron;
  private final HostService hosts;

  AgentCronController(AgentCron cron, HostService hosts) {
    this.cron = cron;
    this.hosts = hosts;
  }

  @GetMapping
  public CronJobsDto list(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name) {
    return cron.list(hosts.requireConnected(hostId), containerId, name);
  }

  @Audited
  @PostMapping
  public CronJobsDto create(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @RequestBody CreateCronJobRequest request) {
    return cron.create(hosts.requireConnected(hostId), containerId, name, request);
  }

  @Audited
  @PatchMapping("/{jobId}")
  public CronJobsDto update(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String jobId,
      @RequestBody UpdateCronJobRequest request) {
    return cron.update(hosts.requireConnected(hostId), containerId, name, jobId, request);
  }

  @Audited
  @PostMapping("/{jobId}/pause")
  public CronJobsDto pause(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String jobId) {
    return cron.setEnabled(hosts.requireConnected(hostId), containerId, name, jobId, false);
  }

  @Audited
  @PostMapping("/{jobId}/resume")
  public CronJobsDto resume(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String jobId) {
    return cron.setEnabled(hosts.requireConnected(hostId), containerId, name, jobId, true);
  }

  /** Asks for the job on the next scheduler tick, rather than waiting for its schedule. */
  @Audited
  @PostMapping("/{jobId}/run")
  public CronJobsDto runNow(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String jobId) {
    return cron.runNow(hosts.requireConnected(hostId), containerId, name, jobId);
  }

  @Audited
  @DeleteMapping("/{jobId}")
  public CronJobsDto remove(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String jobId) {
    return cron.remove(hosts.requireConnected(hostId), containerId, name, jobId);
  }
}
