package missioncontrol.schedules;

import com.github.dockerjava.api.exception.NotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Stream;
import missioncontrol.agents.RoutedFiles;
import missioncontrol.agents.RoutedRuns;
import missioncontrol.agents.api.FileListingDto;
import missioncontrol.agents.api.RunDto;
import missioncontrol.agents.api.RunSettingsDto;
import missioncontrol.audit.AuditLog;
import missioncontrol.audit.McpExecSwitch;
import missioncontrol.framework.AgentRuns;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.LogLineDto;
import missioncontrol.framework.ResourceConflictException;
import missioncontrol.hosts.HostService;
import missioncontrol.schedules.Schedule.Cycle;
import missioncontrol.schedules.Schedule.Result;
import missioncontrol.schedules.Schedule.Spec;
import missioncontrol.schedules.Schedule.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs agents on time, for a framework that has no scheduler of its own.
 *
 * <p>It lives here and not in the container because a sequence spans agents, and because a loop
 * in a container ends with every update of it. What it knows is in SQLite and is written before
 * it acts: a cycle's run id is saved, then launched, and {@link AgentRuns#start} launches an id
 * once. So a restart at any point carries on where it was, starting nothing twice.
 *
 * <p>A due time that finds the cycle before still going, or that passed while this server was
 * down, is counted as skipped and never made up for.
 */
@Component
public class ScheduleEngine {

  private static final Logger log = LoggerFactory.getLogger(ScheduleEngine.class);

  /** A due time noticed later than this was missed. Ticks are seconds apart, so only a server
   *  that was not running is this late. */
  private static final long LATE_MS = 60_000;

  /** How long a step waits for a container that is being restarted, or replaced. */
  private static final long PATIENCE_MS = 10 * 60_000;

  private static final int MAX_RESULT = 1_000;
  private static final int SHOWN_EVENTS = 50;

  private final ScheduleRepository repository;
  private final RoutedRuns runs;
  private final RoutedFiles files;
  private final HostService hosts;
  private final AuditLog audit;
  private final McpExecSwitch exec;
  private final Clock clock;
  private final Executor executor;

  private final Map<String, Object> locks = new ConcurrentHashMap<>();
  private final Set<String> working = ConcurrentHashMap.newKeySet();

  @Autowired
  ScheduleEngine(ScheduleRepository repository, RoutedRuns runs, RoutedFiles files, HostService hosts,
      AuditLog audit, McpExecSwitch exec) {
    // a thread each, since one container that does not answer must not hold up the others
    this(repository, runs, files, hosts, audit, exec, Clock.systemDefaultZone(),
        Executors.newVirtualThreadPerTaskExecutor());
  }

  ScheduleEngine(ScheduleRepository repository, RoutedRuns runs, RoutedFiles files, HostService hosts,
      AuditLog audit, McpExecSwitch exec, Clock clock, Executor executor) {
    this.repository = repository;
    this.runs = runs;
    this.files = files;
    this.hosts = hosts;
    this.audit = audit;
    this.exec = exec;
    this.clock = clock;
    this.executor = executor;
  }

  // ── time passing ───────────────────────────────────────────────────────────

  @Scheduled(fixedDelayString = "${mc.schedule-tick:PT5S}")
  void tick() {
    repository.ready(clock.millis()).forEach(this::advanceSoon);
  }

  private void advanceSoon(String id) {
    if (!working.add(id)) return;
    executor.execute(() -> {
      try {
        advance(id);
      } catch (RuntimeException e) {
        log.error("schedule {} could not be advanced; the next tick tries again", id, e);
      } finally {
        working.remove(id);
      }
    });
  }

  private void advance(String id) {
    synchronized (lock(id)) {
      Schedule schedule = repository.find(id).orElse(null);
      if (schedule == null || schedule.state == State.ended) return;
      takeDueTimes(schedule);
      if (schedule.cycle != null) work(schedule);
      if (schedule.cycle == null && over(schedule)) finish(schedule);
    }
  }

  private Object lock(String id) {
    return locks.computeIfAbsent(id, key -> new Object());
  }

  private void takeDueTimes(Schedule schedule) {
    long now = clock.millis();
    if (schedule.state != State.active || schedule.nextRunAt == null || schedule.nextRunAt > now) return;
    int due = 0;
    long last = 0;
    Long next = schedule.nextRunAt;
    for (; next != null && next <= now; next = schedule.next(next, clock.getZone())) {
      last = next;
      due++;
    }
    schedule.nextRunAt = next;
    boolean onTime = now - last <= LATE_MS;
    int missed = onTime ? due - 1 : due;
    if (missed > 0) {
      schedule.skipped += missed;
      event(schedule, "warn", null, "missed " + missed + " due time" + (missed == 1 ? "" : "s")
          + ": Mission Control was not running");
    }
    if (onTime && schedule.cycle != null) {
      schedule.skipped++;
      event(schedule, "warn", null, "skipped a due time: the cycle before is still running");
    } else if (onTime) {
      schedule.started++;
      if (schedule.exhausted()) schedule.nextRunAt = null;
      begin(schedule, "cycle " + schedule.started);
    }
    repository.save(schedule);
  }

  private void begin(Schedule schedule, String what) {
    schedule.cycle = Cycle.at(clock.millis(), 0);
    event(schedule, "info", null, what + " started");
  }

  /** No cycle will begin any more. A paused one has not decided yet. */
  private static boolean over(Schedule schedule) {
    return schedule.state == State.stopping
        || schedule.state == State.active && schedule.nextRunAt == null;
  }

  private void finish(Schedule schedule) {
    if (schedule.spec.finalStep() == null) {
      end(schedule, null);
      return;
    }
    schedule.cycle = Cycle.at(clock.millis(), schedule.spec.steps().size());
    repository.save(schedule);
    work(schedule);
  }

  private void end(Schedule schedule, String reason) {
    schedule.endReason = reason != null ? reason
        : schedule.state == State.stopping ? "stopped" : schedule.exhausted() ? "repeat" : "until";
    schedule.state = State.ended;
    schedule.endedAt = clock.millis();
    schedule.nextRunAt = null;
    schedule.cycle = null;
    repository.save(schedule);
    event(schedule, "info", null, "ended (" + schedule.endReason + "): " + schedule.done + " done, "
        + schedule.failed + " failed, " + schedule.skipped + " skipped");
  }

  // ── a cycle ────────────────────────────────────────────────────────────────

  /** Takes the cycle as far as it goes without waiting. */
  private void work(Schedule schedule) {
    while (schedule.cycle != null) {
      Cycle cycle = schedule.cycle;
      ScheduleStep step = schedule.step();
      RunDto run;
      try {
        if (schedule.state == State.stopping && !cycle.launched() && !schedule.inFinalStep()
            && !startedUnheard(schedule)) {
          event(schedule, "info", step.agent(), "not started: the schedule is being stopped");
          schedule.cycle = null;
          repository.save(schedule);
          return;
        }
        DockerHostRef host = hosts.ref(schedule.hostId);
        if (cycle.runId() == null && !needed(host, schedule.containerId, step)) {
          schedule.result(new Result("not_needed", clock.millis(), null, null, null));
          event(schedule, "info", step.agent(), "not needed: no " + step.when().files());
          stepDone(schedule);
          continue;
        }
        run = launchOrLook(schedule, host, step);
      } catch (IllegalArgumentException | NoSuchElementException | ResourceConflictException
          | UnsupportedOperationException refused) {
        stepFailed(schedule, "error", refused.getMessage(), null);
        continue;
      } catch (RuntimeException unreachable) {
        if (keepsTrying(schedule, unreachable)) return;
        stepFailed(schedule, "error", "the container did not answer: " + unreachable.getMessage(), null);
        if (unreachable instanceof NotFoundException) end(schedule, "container_gone");
        continue;
      }
      if (!run.status().ended()) return;
      if (run.status() == RunDto.Status.ok) {
        // before the save: a restart in between looks at the run again, and says the same again
        audit.runEnded(run.runId(), run.status().name());
        schedule.result(new Result("ok", clock.millis(), run.runId(), cut(run.result()), null));
        event(schedule, "info", step.agent(), "ok: run " + run.runId());
        stepDone(schedule);
      } else {
        stepFailed(schedule, run.status().name(), run.error(), run);
      }
    }
  }

  /** Whether the container has a run whose start was asked for and never answered. */
  private boolean startedUnheard(Schedule schedule) {
    if (schedule.cycle.runId() == null) return false;
    try {
      DockerHostRef host = hosts.ref(schedule.hostId);
      runs.of(host, schedule.containerId)
          .get(host, schedule.containerId, schedule.step().agent(), schedule.cycle.runId());
      return true;
    } catch (NoSuchElementException unknown) {
      return false;
    }
  }

  private RunDto launchOrLook(Schedule schedule, DockerHostRef host, ScheduleStep step) {
    Cycle cycle = schedule.cycle;
    if (cycle.runId() == null) {
      cycle = new Cycle(cycle.startedAt(), cycle.step(), AgentRuns.newRunId(), false, cycle.troubleSince());
      schedule.cycle = cycle;
      repository.save(schedule);
    }
    AgentRuns agent = runs.of(host, schedule.containerId);
    RunDto run = cycle.launched()
        ? agent.get(host, schedule.containerId, step.agent(), cycle.runId())
        : agent.start(host, schedule.containerId, step.agent(), cycle.runId(), step.request());
    if (!cycle.launched() || cycle.troubleSince() != null) {
      schedule.cycle = new Cycle(cycle.startedAt(), cycle.step(), cycle.runId(), true, null);
      repository.save(schedule);
    }
    if (!cycle.launched()) {
      audit.record("schedule", schedule.hostId + "/" + schedule.containerId + "/" + step.agent(),
          "schedule " + schedule.id, "run " + run.runId(), run.status().name());
      event(schedule, "info", step.agent(), "started run " + run.runId());
    }
    return run;
  }

  /** Notes that the container does not answer, and whether that is still worth waiting for. */
  private boolean keepsTrying(Schedule schedule, RuntimeException unreachable) {
    Cycle cycle = schedule.cycle;
    long now = clock.millis();
    if (cycle.troubleSince() == null) {
      schedule.cycle = new Cycle(cycle.startedAt(), cycle.step(), cycle.runId(), cycle.launched(), now);
      repository.save(schedule);
      event(schedule, "warn", schedule.step().agent(),
          "waiting for the container: " + unreachable.getMessage());
      return true;
    }
    return now - cycle.troubleSince() < PATIENCE_MS;
  }

  private void stepDone(Schedule schedule) {
    if (schedule.inFinalStep()) {
      end(schedule, null);
      return;
    }
    int next = schedule.cycle.step() + 1;
    if (next < schedule.spec.steps().size()) {
      schedule.cycle = Cycle.at(schedule.cycle.startedAt(), next);
    } else {
      schedule.cycle = null;
      schedule.done++;
    }
    repository.save(schedule);
  }

  private void stepFailed(Schedule schedule, String status, String error, RunDto run) {
    String agent = schedule.step().agent();
    if (schedule.cycle.runId() != null) audit.runEnded(schedule.cycle.runId(), status);
    schedule.result(new Result(status, clock.millis(), schedule.cycle.runId(),
        run == null ? null : cut(run.result()), cut(error)));
    event(schedule, "error", agent, status + (error == null ? "" : ": " + cut(error))
        + (schedule.inFinalStep() ? "" : " — the rest of this cycle is dropped"));
    if (schedule.inFinalStep()) {
      end(schedule, null);
      return;
    }
    // one that was told to stop did not fail
    if (schedule.state != State.stopping) schedule.failed++;
    schedule.cycle = null;
    repository.save(schedule);
  }

  private static String cut(String text) {
    return text == null || text.length() <= MAX_RESULT ? text : text.substring(0, MAX_RESULT) + "…";
  }

  /** Whether the step's condition holds. A listing that was cut short is no proof that it does not. */
  private boolean needed(DockerHostRef host, String containerId, ScheduleStep step) {
    if (step.when() == null) return true;
    String wanted = step.when().files();
    int slash = wanted.lastIndexOf('/');
    String folder = slash < 0 ? "" : wanted.substring(0, slash);
    if (Stream.of("*", "?", "[", "{").anyMatch(folder::contains)) {
      throw new IllegalArgumentException("when.files takes a pattern in the file name only: " + wanted);
    }
    PathMatcher name = FileSystems.getDefault().getPathMatcher("glob:" + wanted.substring(slash + 1));
    try {
      FileListingDto listing = files.list(host, containerId, folder);
      return listing.truncated() || listing.entries().stream()
          .anyMatch(entry -> "file".equals(entry.type()) && name.matches(Path.of(entry.name())));
    } catch (NoSuchElementException noFolder) {
      return false;
    }
  }

  private void event(Schedule schedule, String level, String agent, String msg) {
    repository.event(schedule.id, clock.millis(), level, agent, msg);
    log.debug("schedule {} {}: {}", schedule.id, agent, msg);
  }

  // ── what a caller asks for ─────────────────────────────────────────────────

  public ScheduleDto create(CreateScheduleRequest request) {
    long now = clock.millis();
    Schedule schedule = new Schedule(UUID.randomUUID().toString(), request.hostId(), request.containerId(), now);
    schedule.name = request.name().trim();
    schedule.spec = new Spec(request.schedule().trim(), request.repeat(), until(request.until()),
        request.steps(), request.finalStep());
    schedule.nextRunAt = schedule.next(now, clock.getZone());
    if (schedule.nextRunAt == null) {
      throw new IllegalArgumentException("nothing is due before the schedule ends");
    }
    checkSteps(schedule);
    repository.insert(schedule);
    event(schedule, "info", null, "created: " + schedule.spec.schedule());
    return shown(schedule);
  }

  private static Long until(String until) {
    if (until == null || until.isBlank()) return null;
    try {
      return Instant.parse(until.trim()).toEpochMilli();
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(
          "until must be a time with its zone, like 2026-01-31T18:00:00Z, not: " + until);
    }
  }

  /** Everything a step could be refused for later, by somebody who is not there any more to read it. */
  private void checkSteps(Schedule schedule) {
    DockerHostRef host = hosts.requireConnected(schedule.hostId);
    runs.requireFullId(host, schedule.containerId);
    AgentRuns agents = runs.of(host, schedule.containerId);
    List<ScheduleStep> steps = new ArrayList<>(schedule.spec.steps());
    if (schedule.spec.finalStep() != null) steps.add(schedule.spec.finalStep());
    for (ScheduleStep step : steps) {
      agents.check(step.request());
      // 404 for an agent that is not there
      RunSettingsDto saved = agents.settings(host, schedule.containerId, step.agent());
      exec.require(AgentRuns.WIDENING, () -> agents.widens(step.request(), saved));
      needed(host, schedule.containerId, step);
    }
  }

  /** @param containerId null for those of every container */
  public List<ScheduleDto> list(String hostId, String containerId) {
    return (containerId == null ? repository.findAll() : repository.findByContainer(containerId)).stream()
        .filter(schedule -> hostId == null || hostId.equals(schedule.hostId))
        .map(schedule -> ScheduleDto.of(schedule, null)).toList();
  }

  public ScheduleDto get(String id) {
    return shown(find(id));
  }

  private Schedule find(String id) {
    return repository.find(id).orElseThrow(() -> new NoSuchElementException("unknown schedule: " + id));
  }

  private ScheduleDto shown(Schedule schedule) {
    return ScheduleDto.of(schedule, repository.events(schedule.id, SHOWN_EVENTS));
  }

  /** Under the schedule's lock: a change of one that has not ended. */
  private ScheduleDto change(String id, Consumer<Schedule> change) {
    synchronized (lock(id)) {
      Schedule schedule = find(id);
      if (schedule.state == State.ended) {
        throw new ResourceConflictException("the schedule has ended — create a new one");
      }
      change.accept(schedule);
      repository.save(schedule);
      return shown(schedule);
    }
  }

  private static void notStopping(Schedule schedule) {
    if (schedule.state == State.stopping) {
      throw new ResourceConflictException("the schedule is being stopped");
    }
  }

  /** No further cycle begins; one that is running goes on to its end. */
  public ScheduleDto pause(String id) {
    return change(id, schedule -> {
      notStopping(schedule);
      if (schedule.state == State.paused) return;
      schedule.state = State.paused;
      schedule.nextRunAt = null;
      event(schedule, "info", null, "paused");
    });
  }

  public ScheduleDto resume(String id) {
    return change(id, schedule -> {
      notStopping(schedule);
      if (schedule.state == State.active) return;
      schedule.state = State.active;
      schedule.nextRunAt = schedule.next(clock.millis(), clock.getZone());
      event(schedule, "info", null, "resumed");
    });
  }

  /** One cycle now, on top of those {@code repeat} counts. */
  public ScheduleDto run(String id) {
    ScheduleDto shown = change(id, schedule -> {
      notStopping(schedule);
      if (schedule.cycle != null) throw new ResourceConflictException("a cycle is running already");
      begin(schedule, "an extra cycle");
    });
    advanceSoon(id);
    return shown;
  }

  /**
   * Ends a schedule early: the step that is running goes on to its end, or is cancelled with
   * {@code now}; those after it are dropped; the final step runs.
   */
  public ScheduleDto stop(String id, boolean now) {
    ScheduleDto shown = change(id, schedule -> {
      if (schedule.state != State.stopping) event(schedule, "info", null, "asked to stop");
      schedule.state = State.stopping;
      schedule.nextRunAt = null;
      if (schedule.cycle == null && schedule.spec.finalStep() == null) end(schedule, null);
    });
    if (now && shown.current() != null && shown.current().runId() != null) {
      DockerHostRef host = hosts.requireConnected(shown.hostId());
      runs.of(host, shown.containerId()).cancel(
          host, shown.containerId(), shown.current().agent(), shown.current().runId());
    }
    if (shown.state() != State.ended) advanceSoon(id);
    return shown;
  }

  public void delete(String id) {
    synchronized (lock(id)) {
      if (find(id).cycle != null) {
        throw new ResourceConflictException("the schedule has a run in flight — stop it first");
      }
      repository.delete(id);
    }
    locks.remove(id);
  }

  /**
   * Changes what is asked for in place: a schedule's own times and counters stay. So does what a
   * step allows its agent, and somebody else may have allowed it: a new prompt is held to the same
   * rule as a new schedule.
   */
  ScheduleDto edit(String id, String name, String timing, String prompt, Integer repeat) {
    return change(id, schedule -> {
      notStopping(schedule);
      Spec spec = schedule.spec;
      ScheduleStep only = spec.steps().getFirst();
      if (prompt != null && !prompt.equals(only.prompt())) {
        exec.require(AgentRuns.WIDENING, () -> {
          DockerHostRef host = hosts.requireConnected(schedule.hostId);
          AgentRuns agents = runs.of(host, schedule.containerId);
          return agents.widens(only.request(), agents.settings(host, schedule.containerId, only.agent()));
        });
      }
      List<ScheduleStep> steps = prompt == null ? spec.steps() : List.of(only.withPrompt(prompt));
      schedule.spec = new Spec(timing == null ? spec.schedule() : timing.trim(),
          repeat == null ? spec.repeat() : repeat, spec.until(), steps, spec.finalStep());
      if (name != null) schedule.name = name;
      Long next = schedule.next(clock.millis(), clock.getZone());
      if (schedule.state == State.active) schedule.nextRunAt = next;
      event(schedule, "info", null, "changed: " + schedule.spec.schedule());
    });
  }

  /** The schedules that are still going and would start this agent. */
  public List<String> using(String containerId, String agent) {
    return repository.findByContainer(containerId).stream()
        .filter(schedule -> schedule.state != State.ended && schedule.uses(agent))
        .map(schedule -> schedule.name).toList();
  }

  /** What the schedules of an agent did, oldest first, in the shape of its log. */
  public List<LogLineDto> log(String containerId, String agent, int tail) {
    return repository.findByContainer(containerId).stream().filter(schedule -> schedule.uses(agent))
        .flatMap(schedule -> repository.events(schedule.id, tail).reversed().stream()
            .filter(event -> event.agent() == null || event.agent().equals(agent))
            .map(event -> new LogLineDto(event.at(), event.level(), "schedule", schedule.name + ": " + event.msg())))
        .sorted(Comparator.comparingLong(LogLineDto::ts))
        .toList();
  }
}
