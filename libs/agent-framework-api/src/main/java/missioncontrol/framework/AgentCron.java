package missioncontrol.framework;

import missioncontrol.agents.api.CreateCronJobRequest;
import missioncontrol.agents.api.CronJobsDto;
import missioncontrol.agents.api.UpdateCronJobRequest;

/**
 * A profile's scheduled jobs.
 *
 * <p>The server speaks only this; each agent framework library implements it.
 */
public interface AgentCron {

  CronJobsDto list(DockerHostRef host, String containerId, String profileName);

  CronJobsDto create(DockerHostRef host, String containerId, String profileName, CreateCronJobRequest request);

  CronJobsDto update(DockerHostRef host, String containerId, String profileName, String jobId, UpdateCronJobRequest request);

  CronJobsDto setEnabled(DockerHostRef host, String containerId, String profileName, String jobId, boolean enabled);

  CronJobsDto remove(DockerHostRef host, String containerId, String profileName, String jobId);

  CronJobsDto runNow(DockerHostRef host, String containerId, String profileName, String jobId);
}
