package missioncontrol.schedules;

import jakarta.validation.Valid;
import java.util.List;
import java.util.function.Supplier;
import missioncontrol.audit.AuditLog;
import missioncontrol.audit.Audited;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Agents that run on time, one after the other — see {@link ScheduleEngine}. */
@RestController
@RequestMapping("/api/schedules")
class ScheduleController {

  private final ScheduleEngine engine;

  ScheduleController(ScheduleEngine engine) {
    this.engine = engine;
  }

  private static ScheduleDto audited(ScheduleDto schedule) {
    AuditLog.target(schedule.hostId() + "/" + schedule.containerId());
    AuditLog.detail("schedule " + schedule.id());
    return schedule;
  }

  /** Names the schedule first, so that a refused change is on record with it too. */
  private ScheduleDto audited(String id, Supplier<ScheduleDto> change) {
    AuditLog.detail("schedule " + id);
    return audited(change.get());
  }

  @GetMapping
  List<ScheduleDto> list(@RequestParam(required = false) String hostId,
      @RequestParam(required = false) String containerId) {
    return engine.list(hostId, containerId);
  }

  @GetMapping("/{id}")
  ScheduleDto get(@PathVariable String id) {
    return engine.get(id);
  }

  @Audited
  @PostMapping
  ScheduleDto create(@Valid @RequestBody CreateScheduleRequest request) {
    AuditLog.target(request.hostId() + "/" + request.containerId());
    return audited(engine.create(request));
  }

  @Audited
  @PostMapping("/{id}/pause")
  ScheduleDto pause(@PathVariable String id) {
    return audited(id, () -> engine.pause(id));
  }

  @Audited
  @PostMapping("/{id}/resume")
  ScheduleDto resume(@PathVariable String id) {
    return audited(id, () -> engine.resume(id));
  }

  @Audited
  @PostMapping("/{id}/run")
  ScheduleDto run(@PathVariable String id) {
    return audited(id, () -> engine.run(id));
  }

  @Audited
  @PostMapping("/{id}/stop")
  ScheduleDto stop(@PathVariable String id, @RequestParam(defaultValue = "false") boolean now) {
    return audited(id, () -> engine.stop(id, now));
  }

  @Audited
  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void delete(@PathVariable String id) {
    audited(id, () -> engine.get(id));
    engine.delete(id);
  }
}
