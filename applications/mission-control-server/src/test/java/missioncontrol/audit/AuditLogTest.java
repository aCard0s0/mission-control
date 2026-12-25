package missioncontrol.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import missioncontrol.support.SqliteTestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AuditLogTest {

  private SqliteTestDatabase database;
  private AuditLog log;

  @BeforeEach
  void open() throws Exception {
    database = SqliteTestDatabase.open();
    log = new AuditLog(database.jdbc());
  }

  @AfterEach
  void close() throws Exception {
    database.close();
  }

  @Test
  void theNewestIsFirstAndALongDetailIsCut() {
    log.record("mcp", "dh/c1", "POST /exec", "sh", "200");
    log.record("rest", "dh/c1", "PUT /files", "x".repeat(5_000), "409");

    var recent = log.recent(10);
    assertEquals(2, recent.size());
    assertEquals("409", recent.getFirst().outcome());
    assertTrue(recent.getFirst().detail().length() < 400);
    assertEquals("sh", recent.get(1).detail());
    assertEquals(1, log.recent(1).size());
  }

  @Test
  void theOldestGoOnceItIsFull() {
    // seeded in one statement: a row each would take the test seconds
    database.jdbc().update("""
        WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?)
        INSERT INTO audit_log (at, via, target, route, outcome) SELECT i, 'rest', 't', 'r', '200' FROM n""",
        AuditLog.KEEP);

    log.record("rest", "t", "newest", null, "200");

    assertEquals(AuditLog.KEEP, database.jdbc().queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class));
    assertEquals(2, database.jdbc().queryForObject("SELECT MIN(at) FROM audit_log", Integer.class));
    assertEquals("newest", log.recent(1).getFirst().route());
  }

  @Test
  void aFailureToRecordDoesNotFailWhatHappened() {
    database.jdbc().execute("DROP TABLE audit_log");

    log.record("rest", "t", "r", null, "200");
  }
}
