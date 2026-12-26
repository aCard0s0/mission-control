package missioncontrol.schedules;

import java.util.List;
import java.util.NoSuchElementException;
import missioncontrol.agents.api.CreateCronJobRequest;
import missioncontrol.agents.api.CronJobDto;
import missioncontrol.agents.api.CronJobsDto;
import missioncontrol.agents.api.UpdateCronJobRequest;
import missioncontrol.framework.AgentCron;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.schedules.Schedule.State;
import org.springframework.stereotype.Component;

/**
 * The jobs of one agent whose framework keeps none, as schedules with a single step. One that
 * has more to it than a job can say is not listed: editing it here would lose the rest.
 */
@Component
public class ScheduledCron implements AgentCron {

  private final ScheduleEngine engine;

  ScheduledCron(ScheduleEngine engine) {
    this.engine = engine;
  }

  @Override
  public CronJobsDto list(DockerHostRef host, String containerId, String profileName) {
    // the engine cuts prompts in its listing, and the job form edits this one
    List<CronJobDto> jobs = engine.list(host.id(), containerId).stream()
        .filter(schedule -> isJobOf(schedule, profileName))
        .map(schedule -> job(engine.get(schedule.id()))).toList();
    return new CronJobsDto(jobs, true);
  }

  private static boolean isJobOf(ScheduleDto schedule, String agent) {
    return schedule.steps().size() == 1 && schedule.finalStep() == null
        && schedule.steps().getFirst().step().when() == null
        && schedule.steps().getFirst().step().agent().equals(agent);
  }

  private static CronJobDto job(ScheduleDto schedule) {
    ScheduleDto.Step step = schedule.steps().getFirst();
    Schedule.Result last = step.last();
    boolean active = schedule.state() == State.active;
    return new CronJobDto(schedule.id(), schedule.name(), step.step().prompt(), schedule.schedule(),
        Timing.parse(schedule.schedule()).kind(), "local", active,
        schedule.state() == State.stopping ? "stopping" : schedule.current() != null ? "running" : active ? "scheduled"
            : schedule.state() == State.paused ? "paused" : "done",
        schedule.repeat(), schedule.started(), schedule.createdAt(), schedule.nextRunAt(),
        last == null ? null : last.at(), last == null ? null : last.status(),
        last == null ? null : last.error(), List.of(), schedule.endReason());
  }

  private static void refuse(String deliver, List<String> skills) {
    if (deliver != null && !deliver.isBlank() && !"local".equals(deliver)) {
      throw new IllegalArgumentException("a job of this agent delivers to nobody: leave deliver out");
    }
    if (skills != null && !skills.isEmpty()) {
      throw new IllegalArgumentException("a job of this agent uses the agent's own skills: leave skills out");
    }
  }

  private static String blankToNull(String text) {
    return text == null || text.isBlank() ? null : text.trim();
  }

  @Override
  public CronJobsDto create(DockerHostRef host, String containerId, String profileName, CreateCronJobRequest request) {
    refuse(request.deliver(), request.skills());
    if (blankToNull(request.schedule()) == null || blankToNull(request.prompt()) == null) {
      throw new IllegalArgumentException("a job needs a schedule and a prompt");
    }
    checkRepeat(request.repeat());
    String name = blankToNull(request.name());
    engine.create(new CreateScheduleRequest(host.id(), containerId, name == null ? profileName : name,
        request.schedule(), request.repeat(), null, List.of(new ScheduleStep(
            profileName, request.prompt(), null, null, null, null, null, null, null)), null));
    return list(host, containerId, profileName);
  }

  private static void checkRepeat(Integer repeat) {
    if (repeat != null && repeat < 1) throw new IllegalArgumentException("repeat must be 1 or more");
  }

  private ScheduleDto require(DockerHostRef host, String containerId, String profileName, String jobId) {
    ScheduleDto schedule = engine.get(jobId);
    if (!schedule.hostId().equals(host.id()) || !schedule.containerId().equals(containerId)
        || !isJobOf(schedule, profileName)) {
      throw new NoSuchElementException("unknown job: " + jobId);
    }
    return schedule;
  }

  @Override
  public CronJobsDto update(DockerHostRef host, String containerId, String profileName, String jobId, UpdateCronJobRequest request) {
    refuse(request.deliver(), request.skills());
    checkRepeat(request.repeat());
    require(host, containerId, profileName, jobId);
    engine.edit(jobId, blankToNull(request.name()), blankToNull(request.schedule()),
        blankToNull(request.prompt()), request.repeat());
    return list(host, containerId, profileName);
  }

  @Override
  public CronJobsDto setEnabled(DockerHostRef host, String containerId, String profileName, String jobId, boolean enabled) {
    require(host, containerId, profileName, jobId);
    if (enabled) engine.resume(jobId); else engine.pause(jobId);
    return list(host, containerId, profileName);
  }

  @Override
  public CronJobsDto remove(DockerHostRef host, String containerId, String profileName, String jobId) {
    require(host, containerId, profileName, jobId);
    engine.delete(jobId);
    return list(host, containerId, profileName);
  }

  @Override
  public CronJobsDto runNow(DockerHostRef host, String containerId, String profileName, String jobId) {
    require(host, containerId, profileName, jobId);
    engine.run(jobId);
    return list(host, containerId, profileName);
  }
}
