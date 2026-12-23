package missioncontrol.framework.hermes;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import missioncontrol.agents.api.SessionDto;
import missioncontrol.framework.ContainerExec.ExecResult;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.agents.api.SessionPageDto;
import missioncontrol.framework.UpstreamUnavailableException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Conversations recorded in a profile's SQLite store.
 *
 * <p>Hermes keeps them in {@code state.db}: the {@code sessions} table holds one row per
 * conversation, {@code messages} the turns keyed by {@code session_id}. The container image
 * has python3 but no sqlite3 CLI, so every query shells out to python3 and emits JSON.
 * Session ids and values are passed as argv plus bound query parameters — never
 * interpolated into SQL or shell.
 *
 * <p>Split out of {@link HermesProfiles} to keep those embedded scripts, and the rules about
 * which sqlite errors are degraded rather than surfaced, in one readable place.
 */
@Component
class HermesSessions {

  private static final Logger log = LoggerFactory.getLogger(HermesSessions.class);

  private final HermesContainerFiles files;
  private final ObjectMapper objectMapper;

  HermesSessions(HermesContainerFiles files, ObjectMapper objectMapper) {
    this.files = files;
    this.objectMapper = objectMapper;
  }

  /** What one request may ask for; a page this size is a few hundred KB of JSON over exec. */
  static final int MAX_LIMIT = 500;

  SessionPageDto list(
      DockerHostRef host, String containerId, String profileName, int limit, int offset) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
    }
    if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
    String db = ProfilePaths.stateDb(profileName);
    if (!files.fileExists(host, containerId, db)) {
      return new SessionPageDto(List.of(), 0, 0, limit, offset);
    }
    // Same error rules as readMessages below, for the same store: a schema mismatch (an
    // older/newer hermes) degrades to an empty listing, but a locked or corrupt database
    // raises — a bare `except: print('[]')` here made a corrupt store read as "no sessions"
    // while opening any one of them still failed, two answers about one file.
    //
    // The page bounds are argv and bound parameters like every other value here, and `id`
    // breaks ties in the ordering: two sessions started in the same second would otherwise
    // be free to swap places between one page and the next.
    String py = """
        import sqlite3, json, sys
        db, limit, offset = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
        con = sqlite3.connect('file:%s?mode=ro' % db, uri=True)
        con.row_factory = sqlite3.Row
        try:
            total = con.execute("SELECT COUNT(*) FROM sessions WHERE archived=0").fetchone()[0]
            everything = con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0]
            rows = con.execute(
                "SELECT id, source, title, started_at, ended_at, message_count "
                "FROM sessions WHERE archived=0 ORDER BY started_at DESC, id LIMIT ? OFFSET ?",
                (limit, offset)).fetchall()
        except sqlite3.OperationalError as e:
            msg = str(e).lower()
            if 'locked' in msg or 'malformed' in msg or 'corrupt' in msg:
                raise
            print('{"total":0,"archived":0,"rows":[]}'); sys.exit(0)
        print(json.dumps({'total': total, 'archived': everything - total,
                          'rows': [dict(r) for r in rows]}))
        """;
    ExecResult r = HermesContainerFiles.naming("list sessions (profile " + profileName + ")",
        () -> files.exec(host, containerId, List.of(
            "python3", "-c", py, db, String.valueOf(limit), String.valueOf(offset))));
    return parseSessionPage(r.stdout(), limit, offset);
  }

  /** Sessions fetched per exec during an export: bounds the output one exec holds in memory. */
  // ponytail: bounded by count, not bytes — one session with a very large history is still
  // buffered whole. Page by accumulated size if a single conversation ever outgrows the heap.
  static final int EXPORT_PAGE = 50;

  /**
   * Every session in the store, archived ones included — the number an export promises.
   * Zero for a profile with no store yet.
   */
  int count(DockerHostRef host, String containerId, String profileName) {
    String db = ProfilePaths.stateDb(profileName);
    if (!files.fileExists(host, containerId, db)) return 0;
    String py = """
        import sqlite3, sys
        con = sqlite3.connect('file:%s?mode=ro' % sys.argv[1], uri=True)
        print(con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0])
        """;
    ExecResult r = HermesContainerFiles.naming("count sessions (profile " + profileName + ")",
        () -> files.exec(host, containerId, List.of("python3", "-c", py, db)));
    try {
      return Integer.parseInt(r.stdout().trim());
    } catch (NumberFormatException e) {
      throw new UpstreamUnavailableException(
          "count sessions (profile " + profileName + ") answered with something that is not a count");
    }
  }

  /**
   * Writes every session of each named profile to {@code out} as NDJSON, for a backup.
   *
   * <p>Everything, deliberately: archived sessions, inactive messages and every column either
   * table has ({@code SELECT *}), with none of the caps the dashboard's own reads apply. The
   * listing hides archived rows and a conversation view stops at 4000 messages — fine for a
   * screen, and exactly what made it impossible to prove a backup complete before deleting
   * the container it came from.
   *
   * <p>The stream brackets itself so its reader can tell: a first line saying how many
   * sessions to expect, one line per session, and a last line that is {@code "type":"end"}
   * only if every page was read. A failure part-way cannot change a status that has already
   * been sent, so it is written as a {@code "type":"error"} line instead and no end follows.
   *
   * <p>Paged by {@code rowid}, not by offset: a session recorded while the export runs lands
   * after the cursor and is picked up, rather than shifting every later row by one.
   *
   * @param expected profile → session count, from {@link #count} — taken before the first
   *     byte is written so that an unreachable container is still an ordinary error response
   */
  void export(DockerHostRef host, String containerId, Map<String, Integer> expected,
      java.io.OutputStream out) throws java.io.IOException {
    int promised = expected.values().stream().mapToInt(Integer::intValue).sum();
    writeLine(out, objectMapper.writeValueAsString(Map.of(
        "type", "export",
        "exportedAt", java.time.Instant.now().toString(),
        "profiles", expected,
        "sessions", promised)));
    // counted where each line is written, not returned per profile: a profile that fails on
    // its third page has still written two, and the error line has to say so
    int[] written = {0};
    try {
      for (String profileName : expected.keySet()) {
        exportProfile(host, containerId, profileName, out, written);
      }
    } catch (RuntimeException e) {
      log.warn("session export from {} stopped after {} of {} sessions: {}",
          containerId.substring(0, Math.min(12, containerId.length())), written[0], promised,
          e.getMessage());
      writeLine(out, objectMapper.writeValueAsString(Map.of(
          "type", "error",
          "error", briefly(e.getMessage()),
          "sessions", written[0])));
      return;
    }
    writeLine(out, objectMapper.writeValueAsString(Map.of(
        "type", "end", "sessions", written[0], "complete", true)));
  }

  private void exportProfile(DockerHostRef host, String containerId, String profileName,
      java.io.OutputStream out, int[] written) throws java.io.IOException {
    String db = ProfilePaths.stateDb(profileName);
    if (!files.fileExists(host, containerId, db)) return;
    // No degraded path here, unlike the two reads below: a schema this cannot read must stop
    // the export, because a backup that silently skips what it could not read is the failure
    // this exists to prevent. Bytes become hex so that every row is JSON whatever it holds.
    String py = """
        import sqlite3, json, sys
        db, profile, limit, after = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
        con = sqlite3.connect('file:%s?mode=ro' % db, uri=True)
        con.row_factory = sqlite3.Row
        def plain(row):
            return {k: (row[k].hex() if isinstance(row[k], (bytes, bytearray)) else row[k])
                    for k in row.keys()}
        last = None
        for r in con.execute(
                "SELECT rowid AS mc_rowid, * FROM sessions WHERE rowid > ? ORDER BY rowid LIMIT ?",
                (after, limit)).fetchall():
            session = plain(r)
            last = session.pop('mc_rowid')
            messages = [plain(m) for m in con.execute(
                "SELECT * FROM messages WHERE session_id=? ORDER BY rowid", (r['id'],))]
            print(json.dumps({'type': 'session', 'profile': profile,
                              'session': session, 'messages': messages}))
        print(json.dumps({'next': last}))
        """;
    long after = 0;
    while (true) {
      String cursor = String.valueOf(after);
      ExecResult r = HermesContainerFiles.naming("export sessions (profile " + profileName + ")",
          () -> files.exec(host, containerId, List.of("python3", "-c", py, db, profileName,
              String.valueOf(EXPORT_PAGE), cursor)));
      List<String> lines = r.stdout().lines().filter(line -> !line.isBlank()).toList();
      if (lines.isEmpty()) {
        throw new UpstreamUnavailableException(
            "export sessions (profile " + profileName + ") answered with nothing");
      }
      for (String session : lines.subList(0, lines.size() - 1)) {
        writeLine(out, session);
        written[0]++;
      }
      var next = objectMapper.readTree(lines.getLast()).path("next");
      if (!next.isNumber()) return;   // a page with no sessions: the cursor is past the end
      after = next.asLong();
    }
  }

  /** A failure's first line, capped — the server's {@code ApiErrors.brief}, which this library cannot see. */
  private static String briefly(String message) {
    String line = HermesCli.firstLine(message, 300);
    return line.isEmpty() ? "request failed" : line;
  }

  private static void writeLine(java.io.OutputStream out, String line) throws java.io.IOException {
    out.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    out.write('\n');
    out.flush();   // a page at a time reaches the client, so a long export shows progress
  }

  /** Returns the chat history (messages) for a session as a JSON array string. */
  String readMessages(DockerHostRef host, String containerId, String profileName, String sessionId) {
    requireSessionId(sessionId);
    String db = ProfilePaths.stateDb(profileName);
    if (!files.fileExists(host, containerId, db)) return "[]";
    // A genuinely empty session yields '[]' (exit 0). Real availability errors
    // (locked, corrupt) still raise -> non-zero exit -> exec(check=true) throws ->
    // the caller surfaces them. But a schema mismatch (an older/newer hermes whose
    // messages table is missing an optional column) is degraded to '[]' rather than
    // 500-ing the whole chat view — only OperationalErrors that aren't "locked"/
    // "corrupt" are swallowed.
    String py = """
        import sqlite3, json, sys
        db, sid = sys.argv[1], sys.argv[2]
        con = sqlite3.connect('file:%s?mode=ro' % db, uri=True)
        con.row_factory = sqlite3.Row
        try:
            rows = con.execute(
                "SELECT role, content, tool_name, tool_calls, reasoning_content, timestamp "
                "FROM messages WHERE session_id=? AND active=1 ORDER BY timestamp, id LIMIT 4000",
                (sid,)).fetchall()
        except sqlite3.OperationalError as e:
            msg = str(e).lower()
            if 'locked' in msg or 'malformed' in msg or 'corrupt' in msg:
                raise
            print('[]'); sys.exit(0)
        out = [{'role': r['role'], 'content': r['content'] or '',
                'toolName': r['tool_name'], 'toolCalls': r['tool_calls'],
                'reasoning': r['reasoning_content'],
                'ts': int((r['timestamp'] or 0) * 1000)} for r in rows]
        print(json.dumps(out))
        """;
    ExecResult r = HermesContainerFiles.naming("read session (profile " + profileName + ")",
        () -> files.exec(host, containerId, List.of("python3", "-c", py, db, sessionId)));
    String out = r.stdout().trim();
    return out.isEmpty() ? "[]" : out;
  }

  void delete(DockerHostRef host, String containerId, String profileName, String sessionId) {
    requireSessionId(sessionId);
    String db = ProfilePaths.stateDb(profileName);
    if (!files.fileExists(host, containerId, db)) {
      throw new IllegalArgumentException("no session store for this profile");
    }
    String py = """
        import sqlite3, sys
        db, sid = sys.argv[1], sys.argv[2]
        con = sqlite3.connect(db, timeout=10)
        con.execute('PRAGMA busy_timeout=10000')
        con.execute('DELETE FROM messages WHERE session_id=?', (sid,))
        con.execute('DELETE FROM sessions WHERE id=?', (sid,))
        con.commit(); con.close()
        """;
    HermesContainerFiles.naming("delete session (profile " + profileName + ")",   // check=true surfaces errors
        () -> files.exec(host, containerId, List.of("python3", "-c", py, db, sessionId)));
  }

  private static void requireSessionId(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new IllegalArgumentException("invalid session id");
    }
  }

  private SessionPageDto parseSessionPage(String json, int limit, int offset) {
    try {
      Map<String, Object> page = objectMapper.readValue(json, new TypeReference<>() {});
      List<SessionDto> out = new ArrayList<>();
      if (page.get("rows") instanceof List<?> rows) {
        for (Object each : rows) {
          if (!(each instanceof Map<?, ?> row)) continue;
          String id = YamlValues.stringValue(row.get("id"));
          if (id.isBlank()) continue;
          String title = YamlValues.stringValue(row.get("title"));
          if (title.isBlank()) title = "(untitled session)";
          String platform = YamlValues.stringValue(row.get("source"));
          if (platform.isBlank()) platform = ProfilePaths.PLATFORM_CLI;
          long startedAt = (long) (YamlValues.toDouble(row.get("started_at")) * 1000);
          int messages = (int) YamlValues.toDouble(row.get("message_count"));
          String status = row.get("ended_at") == null ? "open" : "closed";
          out.add(new SessionDto(id, title, platform, startedAt, messages, status));
        }
      }
      return new SessionPageDto(out, (int) YamlValues.toDouble(page.get("total")),
          (int) YamlValues.toDouble(page.get("archived")), limit, offset);
    } catch (Exception e) {
      // an empty session list and an unreadable one look identical to the operator
      log.warn("could not parse the session rows returned by the profile state db: {}", e.toString());
      return new SessionPageDto(List.of(), 0, 0, limit, offset);
    }
  }
}
