package missioncontrol.schedules;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

/**
 * A schedule and how it is doing. Times are epoch millis, save {@code until}, which is written
 * the way it is asked for.
 *
 * @param state     {@code stopping} covers the rest of the running step and the final step
 * @param endReason {@code repeat}, {@code until}, {@code stopped} or {@code container_gone}
 * @param started   cycles begun on schedule, which is what {@code repeat} counts
 * @param done      cycles whose every step went well
 * @param skipped   due times nothing was started for: the cycle before was still going, or
 *                  Mission Control was not
 * @param events    the latest, newest first; null in a listing
 */
public record ScheduleDto(
    String id, String hostId, String containerId, String name, String schedule, Integer repeat,
    String until, Schedule.State state, String endReason, long createdAt, Long endedAt, Long nextRunAt,
    int started, int done, int skipped, int failed, Current current, List<Step> steps,
    Step finalStep, List<Event> events) {

  /** @param step counted from 1; one more than there are steps for the final one */
  public record Current(int step, String agent, String runId, long cycleStartedAt) {}

  public record Step(@JsonUnwrapped ScheduleStep step, Schedule.Result last) {}

  public record Event(long at, String level, String agent, String msg) {}

  private static final int LISTED_PROMPT = 200;

  static ScheduleDto of(Schedule schedule, List<Event> events) {
    Schedule.Spec spec = schedule.spec;
    int steps = spec.steps().size();
    return new ScheduleDto(schedule.id, schedule.hostId, schedule.containerId, schedule.name,
        spec.schedule(), spec.repeat(),
        spec.until() == null ? null : Instant.ofEpochMilli(spec.until()).toString(),
        schedule.state, schedule.endReason, schedule.createdAt, schedule.endedAt, schedule.nextRunAt,
        schedule.started, schedule.done, schedule.skipped, schedule.failed,
        schedule.cycle == null ? null : new Current(schedule.cycle.step() + 1, schedule.step().agent(),
            schedule.cycle.runId(), schedule.cycle.startedAt()),
        IntStream.range(0, steps).mapToObj(i -> step(schedule, i, spec.steps().get(i), events == null)).toList(),
        spec.finalStep() == null ? null : step(schedule, steps, spec.finalStep(), events == null),
        events);
  }

  private static Step step(Schedule schedule, int index, ScheduleStep step, boolean listed) {
    boolean cut = listed && step.prompt().length() > LISTED_PROMPT;
    return new Step(cut ? step.withPrompt(step.prompt().substring(0, LISTED_PROMPT) + "…") : step,
        index < schedule.results.size() ? schedule.results.get(index) : null);
  }
}
