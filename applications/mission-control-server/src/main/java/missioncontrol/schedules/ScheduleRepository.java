package missioncontrol.schedules;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import missioncontrol.docker.ContainerIdListener;
import missioncontrol.schedules.Schedule.Cycle;
import missioncontrol.schedules.Schedule.Result;
import missioncontrol.schedules.Schedule.Spec;
import missioncontrol.schedules.Schedule.State;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class ScheduleRepository implements ContainerIdListener {

  private static final int KEEP_EVENTS = 500;

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;

  private final RowMapper<Schedule> mapper = (rs, n) -> {
    Schedule schedule = new Schedule(rs.getString("id"), rs.getString("host_id"),
        rs.getString("container_id"), rs.getLong("created_at"));
    schedule.name = rs.getString("name");
    schedule.spec = read(rs.getString("spec"), new TypeReference<Spec>() {});
    schedule.state = State.valueOf(rs.getString("state"));
    schedule.endReason = rs.getString("end_reason");
    schedule.endedAt = longOrNull(rs.getLong("ended_at"), rs.wasNull());
    schedule.nextRunAt = longOrNull(rs.getLong("next_run_at"), rs.wasNull());
    schedule.started = rs.getInt("started");
    schedule.done = rs.getInt("done");
    schedule.skipped = rs.getInt("skipped");
    schedule.failed = rs.getInt("failed");
    schedule.cycle = read(rs.getString("cycle"), new TypeReference<Cycle>() {});
    schedule.results = read(rs.getString("results"), new TypeReference<ArrayList<Result>>() {});
    return schedule;
  };

  ScheduleRepository(JdbcTemplate jdbc, ObjectMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  private static Long longOrNull(long value, boolean wasNull) {
    return wasNull ? null : value;
  }

  private <T> T read(String text, TypeReference<T> type) {
    try {
      return text == null ? null : json.readValue(text, type);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("a stored schedule cannot be read", e);
    }
  }

  private String write(Object value) {
    try {
      return value == null ? null : json.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("a schedule cannot be stored", e);
    }
  }

  Optional<Schedule> find(String id) {
    return jdbc.query("SELECT * FROM schedules WHERE id = ?", mapper, id).stream().findFirst();
  }

  List<Schedule> findAll() {
    return jdbc.query("SELECT * FROM schedules ORDER BY created_at DESC, id", mapper);
  }

  List<Schedule> findByContainer(String containerId) {
    return jdbc.query("SELECT * FROM schedules WHERE container_id = ? ORDER BY created_at DESC, id",
        mapper, containerId);
  }

  /** Those with something to do: due, in a cycle, or about to end. */
  List<String> ready(long now) {
    return jdbc.queryForList("""
        SELECT id FROM schedules
         WHERE cycle IS NOT NULL OR state = 'stopping'
            OR state = 'active' AND (next_run_at IS NULL OR next_run_at <= ?)
        """, String.class, now);
  }

  void insert(Schedule schedule) {
    jdbc.update("""
        INSERT INTO schedules (id, host_id, container_id, created_at, name, spec, state, results)
        VALUES (?,?,?,?,?,?,?,?)
        """, schedule.id, schedule.hostId, schedule.containerId, schedule.createdAt, schedule.name,
        write(schedule.spec), schedule.state.name(), write(schedule.results));
    save(schedule);
  }

  /** All but the container, which {@link #onContainerReplaced} may be changing at the same time. */
  void save(Schedule schedule) {
    jdbc.update("""
        UPDATE schedules SET name = ?, spec = ?, state = ?, end_reason = ?, ended_at = ?,
               next_run_at = ?, started = ?, done = ?, skipped = ?, failed = ?, cycle = ?, results = ?
         WHERE id = ?
        """, schedule.name, write(schedule.spec), schedule.state.name(), schedule.endReason,
        schedule.endedAt, schedule.nextRunAt, schedule.started, schedule.done, schedule.skipped,
        schedule.failed, write(schedule.cycle), write(schedule.results), schedule.id);
  }

  void delete(String id) {
    jdbc.update("DELETE FROM schedule_events WHERE schedule_id = ?", id);
    jdbc.update("DELETE FROM schedules WHERE id = ?", id);
  }

  @Override
  public int onContainerReplaced(String hostId, String oldContainerId, String newContainerId) {
    return jdbc.update("UPDATE schedules SET container_id = ? WHERE host_id = ? AND container_id = ?",
        newContainerId, hostId, oldContainerId);
  }

  /** @param agent whose step it is about, or null when it is about the schedule */
  void event(String scheduleId, long at, String level, String agent, String msg) {
    jdbc.update("INSERT INTO schedule_events (schedule_id, at, level, agent, msg) VALUES (?,?,?,?,?)",
        scheduleId, at, level, agent, msg);
    jdbc.update("""
        DELETE FROM schedule_events WHERE schedule_id = ? AND id <=
          (SELECT id FROM schedule_events WHERE schedule_id = ? ORDER BY id DESC LIMIT 1 OFFSET ?)
        """, scheduleId, scheduleId, KEEP_EVENTS);
  }

  /** Newest first. */
  List<ScheduleDto.Event> events(String scheduleId, int limit) {
    return jdbc.query("SELECT * FROM schedule_events WHERE schedule_id = ? ORDER BY id DESC LIMIT ?",
        (rs, n) -> new ScheduleDto.Event(
            rs.getLong("at"), rs.getString("level"), rs.getString("agent"), rs.getString("msg")),
        scheduleId, limit);
  }
}
