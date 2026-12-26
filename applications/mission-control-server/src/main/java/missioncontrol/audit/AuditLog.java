package missioncontrol.audit;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Who ran what, where, and how it ended: commands, file changes, agent runs, schedules and the MCP
 * servers of an agent.
 *
 * <p>It names things and never quotes them. A command is recorded by its program, a file by its
 * path, a run by its id: arguments, contents and prompts may all hold a secret.
 */
@Component
public class AuditLog {

  private static final Logger log = LoggerFactory.getLogger(AuditLog.class);

  static final int KEEP = 10_000;
  private static final int MAX_DETAIL = 300;

  static final String DETAIL = AuditLog.class.getName() + ".detail";
  static final String TARGET = AuditLog.class.getName() + ".target";

  /**
   * @param via     {@code rest}, {@code mcp}, or {@code schedule} for a run nobody asked for just now
   * @param outcome the HTTP status answered, or a word for what had no request
   */
  public record Entry(
      long at, String via, String target, String route, String detail, String outcome) {}

  private final JdbcTemplate jdbc;

  public AuditLog(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** Says what the current request is about, for the entry it will leave. No values, only names. */
  public static void detail(String detail) {
    attribute(DETAIL, detail);
  }

  /** Names the target of a request whose path does not. */
  public static void target(String target) {
    attribute(TARGET, target);
  }

  private static void attribute(String name, String value) {
    RequestAttributes request = RequestContextHolder.getRequestAttributes();
    if (request != null) request.setAttribute(name, value, RequestAttributes.SCOPE_REQUEST);
  }

  /** Never throws: what it records has already happened, and reporting that as failed is worse. */
  public void record(String via, String target, String route, String detail, String outcome) {
    String kept = detail != null && detail.length() > MAX_DETAIL
        ? detail.substring(0, MAX_DETAIL) + "…" : detail;
    try {
      jdbc.update("INSERT INTO audit_log (at, via, target, route, detail, outcome) VALUES (?,?,?,?,?,?)",
          System.currentTimeMillis(), via, target, route, kept, outcome);
      jdbc.update("DELETE FROM audit_log WHERE id <= (SELECT MAX(id) FROM audit_log) - ?", KEEP);
    } catch (DataAccessException e) {
      log.error("not in the audit log: {} {} on {} ({}) → {}", via, route, target, kept, outcome, e);
    }
  }

  /** Tells how the run ended that a schedule started, in the entry its start left. Never throws. */
  public void runEnded(String runId, String outcome) {
    try {
      jdbc.update("UPDATE audit_log SET outcome = ? WHERE via = 'schedule' AND detail = ?",
          outcome, "run " + runId);
    } catch (DataAccessException e) {
      log.error("not in the audit log: run {} → {}", runId, outcome, e);
    }
  }

  /** Newest first. */
  public List<Entry> recent(int limit) {
    return jdbc.query("SELECT * FROM audit_log ORDER BY id DESC LIMIT ?", (rs, n) -> new Entry(
        rs.getLong("at"), rs.getString("via"), rs.getString("target"), rs.getString("route"),
        rs.getString("detail"), rs.getString("outcome")), limit);
  }
}
