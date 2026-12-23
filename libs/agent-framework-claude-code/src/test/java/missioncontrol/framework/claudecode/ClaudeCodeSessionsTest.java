package missioncontrol.framework.claudecode;

import static missioncontrol.framework.claudecode.LocalContainer.HOST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import missioncontrol.agents.api.SessionDto;
import missioncontrol.agents.api.SessionPageDto;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code sessions.js}, actually run. The records are the shapes 2.1.357 wrote in a container,
 * cut down to the keys that matter and a few the script has to step over. Skipped without node.
 */
class ClaudeCodeSessionsTest {

  private static final String PROJECT = "/data/profiles/ops/projects/-data-workspace/";
  private static final String TALK = """
      {"type":"queue-operation","operation":"enqueue","timestamp":"2026-12-23T20:52:57.168Z","content":"hello"}
      {"type":"user","isSidechain":false,"entrypoint":"cli","timestamp":"2026-12-23T20:52:57.226Z","message":{"role":"user","content":"list the files\\nplease"}}
      {"type":"attachment","timestamp":"2026-12-23T20:52:57.300Z","attachment":{"type":"date"}}
      {"type":"user","isMeta":true,"timestamp":"2026-12-23T20:52:57.310Z","message":{"role":"user","content":"injected"}}
      {"type":"assistant","timestamp":"2026-12-23T20:52:58Z","message":{"role":"assistant","content":[{"type":"thinking","thinking":"hm"},{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"ls"}},{"type":"block_of_tomorrow"}]}}
      {"type":"user","timestamp":"2026-12-23T20:52:59Z","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"a.txt"}]}}
      {"type":"assistant","isSidechain":true,"timestamp":"2026-12-23T20:53:00Z","message":{"role":"assistant","content":"a subagent's"}}
      {"type":"assistant","timestamp":"2026-12-23T20:53:01Z","message":{"role":"assistant","content":[{"type":"text","text":"héllo"}]}}
      {"type":"assistant","timest""";

  @TempDir
  Path root;

  private LocalContainer container;
  private ClaudeCodeSessions sessions;
  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void threeSessions() throws Exception {
    boolean node;
    try {
      node = new ProcessBuilder("node", "--version").start().waitFor() == 0;
    } catch (java.io.IOException absent) {
      node = false;
    }
    assumeTrue(node, "node is not installed");
    container = new LocalContainer(root);
    sessions = new ClaudeCodeSessions(new ClaudeCodeContainer(container));
    transcript("talk", TALK, 3000);
    transcript("titled", """
        {"type":"user","timestamp":"2026-12-22T10:00:00Z","message":{"role":"user","content":"x"}}
        {"type":"custom-title","customTitle":"Release notes"}
        {"type":"custom-title","customTitle":{"text":"a shape of tomorrow"}}
        """, 2000);
    transcript("empty", "", 1000);
    container.write(PROJECT + "talk/subagents/agent-1.jsonl", "{}");
  }

  private void transcript(String id, String body, long modified) throws Exception {
    container.write(PROJECT + id + ".jsonl", body);
    Files.setLastModifiedTime(container.file(PROJECT + id + ".jsonl"), FileTime.fromMillis(modified));
  }

  @Test
  void theListIsNewestFirstTitledAndPaged() {
    SessionPageDto page = sessions.list(HOST, "c1", "ops", 2, 0);

    assertEquals(3, page.total());
    assertEquals(3, sessions.count(HOST, "c1", "ops"));
    assertEquals(List.of("talk", "titled"), page.sessions().stream().map(SessionDto::id).toList());
    assertEquals(List.of("list the files", "Release notes"),
        page.sessions().stream().map(SessionDto::title).toList());
    assertEquals(4, page.sessions().getFirst().messages());
    assertEquals("(untitled session)",
        sessions.list(HOST, "c1", "ops", 2, 2).sessions().getFirst().title());
    assertThrows(IllegalArgumentException.class, () -> sessions.list(HOST, "c1", "ops", 0, 0));
  }

  @Test
  void anAgentThatNeverRanHasNoSessions() {
    assertEquals(0, sessions.list(HOST, "c1", "default", 50, 0).total());
  }

  @Test
  void aConversationIsReadAsTheViewerShowsItAndUnknownRecordsAreSteppedOver() throws Exception {
    JsonNode messages = json.readTree(sessions.readMessages(HOST, "c1", "ops", "talk"));

    assertEquals(List.of("user", "assistant", "tool", "assistant"), messages.findValuesAsText("role"));
    assertEquals("Bash", messages.get(1).path("toolName").asText());
    assertEquals("hm", messages.get(1).path("reasoning").asText());
    assertEquals("a.txt", messages.get(2).path("content").asText());
    assertEquals("héllo", messages.get(3).path("content").asText());
    assertThrows(IllegalArgumentException.class,
        () -> sessions.readMessages(HOST, "c1", "ops", "../../default/x"));
  }

  @Test
  void anExportCarriesEveryRecordEvenTheHalfWrittenOne() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    sessions.export(HOST, "c1", Map.of("ops", 3), out);

    List<String> lines = out.toString(StandardCharsets.UTF_8).lines().toList();
    assertEquals(List.of("export", "session", "session", "session", "end"),
        lines.stream().map(this::type).toList());
    assertTrue(lines.stream().anyMatch(line -> line.contains("a subagent's")));
    assertTrue(lines.stream().anyMatch(line -> line.contains("unparsed")));
  }

  private String type(String line) {
    try {
      return json.readTree(line).path("type").asText();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
