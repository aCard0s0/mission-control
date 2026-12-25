package missioncontrol.schedules;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** One row of {@code schedules}. Only {@link ScheduleEngine} changes one, under its lock. */
final class Schedule {

  enum State { active, paused, stopping, ended }

  /** What was asked for. */
  record Spec(String schedule, Integer repeat, Long until, List<ScheduleStep> steps, ScheduleStep finalStep) {}

  /**
   * The cycle in progress.
   *
   * @param step         the place in {@link Spec#steps}, or their number for the final step
   * @param runId        saved before the run is launched, so that a restart in between finds out
   *                     whether it was
   * @param launched     whether the container is known to have it
   * @param troubleSince since when the container does not answer, or null
   */
  record Cycle(long startedAt, int step, String runId, boolean launched, Long troubleSince) {

    static Cycle at(long startedAt, int step) {
      return new Cycle(startedAt, step, null, false, null);
    }
  }

  /** @param status the run's, or {@code not_needed} when its condition was not met */
  record Result(String status, long at, String runId, String result, String error) {}

  final String id;
  final String hostId;
  final String containerId;
  final long createdAt;
  String name;
  Spec spec;
  State state = State.active;
  String endReason;
  Long endedAt;
  Long nextRunAt;
  int started;
  int done;
  int skipped;
  int failed;
  Cycle cycle;
  /** The last result of each step, the final one behind them; null where there is none yet. */
  List<Result> results = new ArrayList<>();

  Schedule(String id, String hostId, String containerId, long createdAt) {
    this.id = id;
    this.hostId = hostId;
    this.containerId = containerId;
    this.createdAt = createdAt;
  }

  boolean exhausted() {
    return spec.repeat() != null && started >= spec.repeat();
  }

  /** The next time a cycle is due, or null when there is no more. */
  Long next(long after, ZoneId zone) {
    if (exhausted()) return null;
    Long next = Timing.parse(spec.schedule()).next(createdAt, after, zone);
    return next == null || spec.until() != null && next >= spec.until() ? null : next;
  }

  boolean inFinalStep() {
    return cycle != null && cycle.step() == spec.steps().size();
  }

  ScheduleStep step() {
    return inFinalStep() ? spec.finalStep() : spec.steps().get(cycle.step());
  }

  boolean uses(String agent) {
    return spec.steps().stream().anyMatch(step -> step.agent().equals(agent))
        || spec.finalStep() != null && spec.finalStep().agent().equals(agent);
  }

  void result(Result result) {
    while (results.size() <= spec.steps().size()) results.add(null);
    results.set(cycle.step(), result);
  }
}
