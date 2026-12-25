package missioncontrol.agents;

import missioncontrol.agents.api.CreateCronJobRequest;
import missioncontrol.agents.api.CronJobsDto;
import missioncontrol.agents.api.UpdateCronJobRequest;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentCron;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.schedules.ScheduledCron;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * AgentCron for whichever framework runs in the container a call names — see {@link RoutedProfiles}.
 * One that can run its agents but not on time gets {@link ScheduledCron}, this server's own.
 */
@Primary
@Component
public class RoutedCron implements AgentCron {

  private final Frameworks frameworks;
  private final ScheduledCron scheduled;

  RoutedCron(Frameworks frameworks, ScheduledCron scheduled) {
    this.frameworks = frameworks;
    this.scheduled = scheduled;
  }

  private AgentCron target(DockerHostRef host, String containerId) {
    AgentFramework framework = frameworks.of(host, containerId);
    AgentCron target = framework.cron();
    if (target == null && framework.runs() != null) return scheduled;
    if (target == null) {
      throw new UnsupportedOperationException(framework.label() + " agents have no scheduled jobs");
    }
    return target;
  }

  @Override
  public CronJobsDto list(DockerHostRef host, String containerId, String profileName) {
    return target(host, containerId).list(host, containerId, profileName);
  }

  @Override
  public CronJobsDto create(DockerHostRef host, String containerId, String profileName, CreateCronJobRequest request) {
    return target(host, containerId).create(host, containerId, profileName, request);
  }

  @Override
  public CronJobsDto update(DockerHostRef host, String containerId, String profileName, String jobId, UpdateCronJobRequest request) {
    return target(host, containerId).update(host, containerId, profileName, jobId, request);
  }

  @Override
  public CronJobsDto setEnabled(DockerHostRef host, String containerId, String profileName, String jobId, boolean enabled) {
    return target(host, containerId).setEnabled(host, containerId, profileName, jobId, enabled);
  }

  @Override
  public CronJobsDto remove(DockerHostRef host, String containerId, String profileName, String jobId) {
    return target(host, containerId).remove(host, containerId, profileName, jobId);
  }

  @Override
  public CronJobsDto runNow(DockerHostRef host, String containerId, String profileName, String jobId) {
    return target(host, containerId).runNow(host, containerId, profileName, jobId);
  }
}
