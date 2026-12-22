package io.hermes.missioncontrol.agents;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hermes.missioncontrol.agents.api.SessionDto;
import io.hermes.missioncontrol.agents.api.SessionPageDto;
import io.hermes.missioncontrol.docker.DockerExecService.ExecResult;
import io.hermes.missioncontrol.docker.DockerHostRef;
import io.hermes.missioncontrol.errors.UpstreamUnavailableException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The session scripts, actually run: the python each one embeds, against a real SQLite file.
 *
 * <p>{@link HermesSessionsTest} stubs what the scripts print, which pins the parsing and says
 * nothing about the SQL. That gap is where a listing capped at 200 lived unnoticed, so the
 * questions a backup depends on are asked of the real thing here: is the count right, do pages
 * tile without a gap or a repeat, and does an export carry every session and every message —
 * the archived and the inactive ones included.
 *
 * <p>The exec seam is replaced by a local process that runs the same argv, with the
 * in-container database path swapped for a temp file. Skipped where there is no python3.
 */
class HermesSessionsScriptTest {

  private static final DockerHostRef HOST = new DockerHostRef("dh-test", "unix:///sock");
  private static final String DB_IN_CONTAINER = ProfilePaths.stateDb("ops");
  private static final int SESSIONS = 123;

  @TempDir
  Path dir;

  private Path db;
  private HermesSessions sessions;
  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void createStore() throws Exception {
    assumeTrue(runs("python3", "-c", "import sqlite3"), "python3 with sqlite3 is not installed");
    db = dir.resolve("state.db");
    // the shape hermes uses, as far as these scripts rely on it, plus a column none of them
    // names — an export has to carry what it was never told about
    String seed = """
        import sqlite3, sys
        con = sqlite3.connect(sys.argv[1])
        con.execute("CREATE TABLE sessions (id TEXT PRIMARY KEY, source TEXT, title TEXT, "
                    "started_at REAL, ended_at REAL, message_count INTEGER, archived INTEGER "
                    "DEFAULT 0, cost_usd REAL)")
        con.execute("CREATE TABLE messages (id INTEGER PRIMARY KEY, session_id TEXT, role TEXT, "
                    "content TEXT, tool_name TEXT, tool_calls TEXT, reasoning_content TEXT, "
                    "timestamp REAL, active INTEGER DEFAULT 1, blob BLOB)")
        for i in range(int(sys.argv[2])):
            sid = 's%03d' % i
            con.execute("INSERT INTO sessions VALUES (?,?,?,?,?,?,?,?)",
                        (sid, 'cli', 'run %d' % i, 1000.0 + i, None, 2, 1 if i % 10 == 0 else 0, 0.5))
            con.execute("INSERT INTO messages (session_id, role, content, timestamp, active, blob) "
                        "VALUES (?,?,?,?,?,?)", (sid, 'user', 'héllo', 1000.0 + i, 1, b'\\x00\\xff'))
            con.execute("INSERT INTO messages (session_id, role, content, timestamp, active) "
                        "VALUES (?,?,?,?,?)", (sid, 'assistant', 'superseded', 1001.0 + i, 0))
        con.commit()
        """;
    assertTrue(runs("python3", "-c", seed, db.toString(), String.valueOf(SESSIONS)));

    HermesContainerFiles files = mock(HermesContainerFiles.class);
    when(files.fileExists(any(), anyString(), anyString())).thenReturn(true);
    when(files.exec(any(), anyString(), anyList())).thenAnswer(call -> local(call.getArgument(2)));
    sessions = new HermesSessions(files, json);
  }

  @Test
  void pagesTileTheUnarchivedSessionsNewestFirstWithNoGapAndNoRepeat() {
    List<String> seen = new ArrayList<>();
    SessionPageDto page;
    int offset = 0;
    do {
      page = sessions.list(HOST, "c1", "ops", 50, offset);
      page.sessions().stream().map(SessionDto::id).forEach(seen::add);
      offset += 50;
    } while (offset < page.total());

    // 13 of the 123 are archived (every tenth, from 0)
    assertEquals(110, page.total());
    assertEquals(13, page.archived());
    assertEquals(110, seen.size());
    assertEquals(110, seen.stream().distinct().count(), "a session came back on two pages");
    assertEquals("s122", seen.getFirst(), "newest first");
    assertFalse(seen.contains("s120"), "an archived session was listed");
  }

  @Test
  void theCountAnExportPromisesIncludesArchivedSessions() {
    assertEquals(SESSIONS, sessions.count(HOST, "c1", "ops"));
  }

  @Test
  void anExportCarriesEverySessionAndEveryMessageAndSaysItIsComplete() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();

    sessions.export(HOST, "c1", Map.of("ops", sessions.count(HOST, "c1", "ops")), out);

    List<JsonNode> lines = new ArrayList<>();
    for (String line : out.toString(StandardCharsets.UTF_8).split("\\n")) lines.add(json.readTree(line));

    JsonNode header = lines.getFirst();
    assertEquals("export", header.path("type").asText());
    assertEquals(SESSIONS, header.path("sessions").asInt());
    assertEquals(SESSIONS, header.path("profiles").path("ops").asInt());

    // three execs' worth (50 + 50 + 23), stitched with nothing dropped at the joins
    List<JsonNode> exported = lines.subList(1, lines.size() - 1);
    assertEquals(SESSIONS, exported.size());
    assertEquals(SESSIONS, exported.stream().map(n -> n.path("session").path("id").asText())
        .distinct().count());
    JsonNode archived = exported.getFirst();
    assertEquals("s000", archived.path("session").path("id").asText());
    assertEquals(1, archived.path("session").path("archived").asInt(), "archived sessions are part of a backup");
    assertEquals("ops", archived.path("profile").asText());
    assertEquals(0.5, archived.path("session").path("cost_usd").asDouble(),
        "a column no script names still has to be carried");
    assertEquals(2, archived.path("messages").size(), "the inactive message is part of a backup too");
    assertEquals("héllo", archived.path("messages").get(0).path("content").asText());
    assertEquals("00ff", archived.path("messages").get(0).path("blob").asText(), "bytes travel as hex");

    JsonNode end = lines.getLast();
    assertEquals("end", end.path("type").asText());
    assertTrue(end.path("complete").asBoolean());
    assertEquals(SESSIONS, end.path("sessions").asInt());
  }

  @Test
  void anExportThatFailsPartWaySaysSoInItsLastLineAndNeverClaimsToBeComplete() throws Exception {
    HermesContainerFiles files = mock(HermesContainerFiles.class);
    when(files.fileExists(any(), anyString(), anyString())).thenReturn(true);
    int[] calls = {0};
    when(files.exec(any(), anyString(), anyList())).thenAnswer(call -> {
      // the first page arrives; the container is gone for the second
      if (++calls[0] > 1) throw new UpstreamUnavailableException("Hermes command timed out after 30s in c1 on dh-test");
      return local(call.getArgument(2));
    });
    ByteArrayOutputStream out = new ByteArrayOutputStream();

    new HermesSessions(files, json).export(HOST, "c1", Map.of("ops", SESSIONS), out);

    String[] lines = out.toString(StandardCharsets.UTF_8).split("\\n");
    JsonNode last = json.readTree(lines[lines.length - 1]);
    // the status was sent with the first byte, so the stream is the only place left to say it
    assertEquals("error", last.path("type").asText());
    assertEquals(50, last.path("sessions").asInt());
    assertTrue(last.path("error").asText().contains("timed out after 30s"), last.toString());
    assertFalse(out.toString(StandardCharsets.UTF_8).contains("\"complete\""));
  }

  /** Runs an in-container argv here, with the container's database path swapped for ours. */
  private ExecResult local(List<String> argv) throws Exception {
    List<String> command = new ArrayList<>(argv);
    command.replaceAll(word -> word.equals(DB_IN_CONTAINER) ? db.toString() : word);
    Process process = new ProcessBuilder(command).redirectErrorStream(false).start();
    String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    assertEquals(0, process.exitValue(), stderr);
    return new ExecResult(0, stdout, stderr);
  }

  private static boolean runs(String... command) {
    try {
      Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
      process.getInputStream().readAllBytes();
      return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
    } catch (Exception e) {
      return false;
    }
  }
}
