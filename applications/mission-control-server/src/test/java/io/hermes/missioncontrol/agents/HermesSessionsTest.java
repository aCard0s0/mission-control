package io.hermes.missioncontrol.agents;

import static io.hermes.missioncontrol.agents.FakeContainer.CONTAINER;
import static io.hermes.missioncontrol.agents.FakeContainer.HOST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hermes.missioncontrol.agents.api.SessionDto;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Reading a profile's conversation store.
 *
 * <p>The container image has python3 but no sqlite3 CLI, so every query is a python script
 * driven over exec with the session id as argv — never interpolated into SQL or shell. Two
 * behaviours matter beyond that: a profile with no {@code state.db} yet is empty rather than
 * an error, and an unparseable answer degrades to "no sessions" rather than 500-ing the
 * agents view, which is exactly why a silently wrong parse would be invisible.
 */
class HermesSessionsTest {

  private static final String DB = "/opt/data/profiles/ops/state.db";

  private HermesSessions sessions(FakeContainer container) {
    return new HermesSessions(container.files(), new ObjectMapper());
  }

  /** The listing script's answer around some rows, as it prints it. */
  private static String page(String rows) {
    return "{\"total\":7,\"archived\":2,\"rows\":" + rows + "}";
  }

  // ── listing ────────────────────────────────────────────────────────────────

  @Test
  void aPageSaysHowManySessionsThereAreAndHowManyItLeavesOut() {
    // exactly 200 rows from a capped query could not be told from "that is all of them"
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM sessions", page("[]"));

    var listed = sessions(container).list(HOST, CONTAINER, "ops", 50, 100);

    assertEquals(7, listed.total());
    assertEquals(2, listed.archived(), "archived sessions are never listed, so they are counted");
    assertEquals(50, listed.limit());
    assertEquals(100, listed.offset());
  }

  @Test
  void thePageBoundsReachTheQueryAsArgumentsNotAsSqlText() {
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM sessions", page("[]"));

    sessions(container).list(HOST, CONTAINER, "ops", 50, 100);

    List<String> argv = container.executed().stream()
        .filter(command -> command.contains("python3")).findFirst().orElseThrow();
    assertEquals(List.of(DB, "50", "100"), argv.subList(argv.size() - 3, argv.size()));
    assertTrue(argv.get(argv.indexOf("-c") + 1).contains("LIMIT ? OFFSET ?"));
  }

  @Test
  void aPageSizeOutsideWhatOneRequestMayAskForIsRefusedBeforeAnythingRuns() {
    FakeContainer container = new FakeContainer().file(DB, "");

    assertThrows(IllegalArgumentException.class,
        () -> sessions(container).list(HOST, CONTAINER, "ops", 0, 0));
    assertThrows(IllegalArgumentException.class,
        () -> sessions(container).list(HOST, CONTAINER, "ops", 501, 0));
    assertThrows(IllegalArgumentException.class,
        () -> sessions(container).list(HOST, CONTAINER, "ops", 200, -1));
    assertEquals(List.of(), container.executed());
  }

  @Test
  void rowsAreMappedWithSecondsPromotedToMillis() {
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM sessions", page("""
            [{"id":"s1","source":"slack","title":"Deploy review",
              "started_at":1783765479.656,"ended_at":null,"message_count":12}]
            """));

    SessionDto session = sessions(container).list(HOST, CONTAINER, "ops", 200, 0).sessions().getFirst();

    assertEquals("s1", session.id());
    assertEquals("Deploy review", session.title());
    assertEquals("slack", session.platform());
    assertEquals(1783765479656L, session.startedAt());
    assertEquals(12, session.messages());
    assertEquals("open", session.status(), "a session with no ended_at is still open");
  }

  @Test
  void anEndedSessionIsClosed() {
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM sessions", page("""
            [{"id":"s1","source":"cli","title":"t","started_at":1,
              "ended_at":2,"message_count":1}]
            """));

    assertEquals("closed", sessions(container).list(HOST, CONTAINER, "ops", 200, 0).sessions().getFirst().status());
  }

  @Test
  void missingTitleAndSourceGetDisplayableDefaults() {
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM sessions", page("""
            [{"id":"s1","source":null,"title":null,"started_at":null,
              "ended_at":null,"message_count":null}]
            """));

    SessionDto session = sessions(container).list(HOST, CONTAINER, "ops", 200, 0).sessions().getFirst();
    assertEquals("(untitled session)", session.title());
    assertEquals("cli", session.platform());
    assertEquals(0, session.startedAt());
    assertEquals(0, session.messages());
  }

  @Test
  void aRowWithNoIdIsDroppedRatherThanListedUnopenable() {
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM sessions", page("""
            [{"id":"","source":"cli","title":"ghost","started_at":1,"ended_at":null,
              "message_count":1},
             {"id":"s2","source":"cli","title":"real","started_at":1,"ended_at":null,
              "message_count":1}]
            """));

    assertEquals(List.of("s2"),
        sessions(container).list(HOST, CONTAINER, "ops", 200, 0).sessions().stream().map(SessionDto::id).toList());
  }

  @Test
  void aProfileWithNoStoreYetHasNoSessionsAndIsNotQueried() {
    FakeContainer container = new FakeContainer();   // no state.db

    assertEquals(List.of(), sessions(container).list(HOST, CONTAINER, "ops", 200, 0).sessions());
    assertTrue(container.executed().stream()
        .noneMatch(argv -> argv.contains("python3")), "the store was queried anyway");
  }

  @Test
  void anUnparseableAnswerDegradesToNoSessions() {
    // the python script prints '[]' on its own failures, but a truncated or
    // non-JSON answer must not surface as a 500 on the agents view
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM sessions", "Traceback (most recent call last): …");

    assertEquals(List.of(), sessions(container).list(HOST, CONTAINER, "ops", 200, 0).sessions());
  }

  // ── messages ───────────────────────────────────────────────────────────────

  @Test
  void messagesArePassedThroughAsTheJsonTheScriptEmitted() {
    FakeContainer container = new FakeContainer()
        .file(DB, "")
        .onCommand("FROM messages", "[{\"role\":\"user\",\"content\":\"hi\"}]\n");

    assertEquals("[{\"role\":\"user\",\"content\":\"hi\"}]",
        sessions(container).readMessages(HOST, CONTAINER, "ops", "s1"));
  }

  @Test
  void anEmptyAnswerBecomesAnEmptyArrayRatherThanABlankBody() {
    FakeContainer container = new FakeContainer().file(DB, "").onCommand("FROM messages", "   ");

    assertEquals("[]", sessions(container).readMessages(HOST, CONTAINER, "ops", "s1"));
  }

  @Test
  void aProfileWithNoStoreHasNoHistory() {
    assertEquals("[]", sessions(new FakeContainer()).readMessages(HOST, CONTAINER, "ops", "s1"));
  }

  @Test
  void bothReadsAreCheckedSoALockedOrCorruptStoreSurfaces() {
    // both scripts re-raise locked/corrupt failures and degrade only a schema mismatch to
    // '[]', so only the checked exec turns that non-zero exit into an error the operator
    // sees. The listing used to swallow everything: a corrupt store read as "no sessions"
    // while opening any one of them still failed — two answers about one file.
    FakeContainer container = new FakeContainer().file(DB, "")
        .onCommand("FROM sessions", page("[]"))
        .onCommand("FROM messages", "[]");

    sessions(container).list(HOST, CONTAINER, "ops", 200, 0).sessions();
    verify(container.dockerExec()).runAsUser(any(), anyString(), anyString(),
        argThat(argv -> argv.size() > 2 && argv.get(2).contains("FROM sessions")),
        anyString(), eq(true), anyBoolean(), any(Duration.class));

    sessions(container).readMessages(HOST, CONTAINER, "ops", "s1");
    verify(container.dockerExec()).runAsUser(any(), anyString(), anyString(),
        argThat(argv -> argv.size() > 2 && argv.get(2).contains("FROM messages")),
        anyString(), eq(true), anyBoolean(), any(Duration.class));
  }

  // ── deletion ───────────────────────────────────────────────────────────────

  @Test
  void deletionRunsAgainstTheProfilesOwnStore() {
    FakeContainer container = new FakeContainer().file(DB, "");

    sessions(container).delete(HOST, CONTAINER, "ops", "s1");

    List<String> argv = container.executed().stream()
        .filter(a -> a.contains("python3")).findFirst().orElseThrow();
    assertEquals("python3", argv.getFirst());
    assertEquals("-c", argv.get(1));
    assertTrue(argv.get(2).contains("DELETE FROM sessions"));
    // db and id are argv, so neither can be read as SQL or shell
    assertEquals(List.of(DB, "s1"), argv.subList(3, argv.size()));
  }

  @Test
  void deletingFromAProfileWithNoStoreIsRejectedRatherThanSilentlyDoingNothing() {
    assertThrows(IllegalArgumentException.class,
        () -> sessions(new FakeContainer()).delete(HOST, CONTAINER, "ops", "s1"));
  }

  // ── input validation ───────────────────────────────────────────────────────

  @Test
  void aBlankSessionIdIsRejectedBeforeAnyQuery() {
    FakeContainer container = new FakeContainer().file(DB, "");
    HermesSessions sessions = sessions(container);

    for (String id : new String[] {null, "", "   "}) {
      assertThrows(IllegalArgumentException.class,
          () -> sessions.readMessages(HOST, CONTAINER, "ops", id), "id=" + id);
      assertThrows(IllegalArgumentException.class,
          () -> sessions.delete(HOST, CONTAINER, "ops", id), "id=" + id);
    }
    assertEquals(List.of(), container.executed());
  }

  @Test
  void aProfileNameThatCouldEscapeTheProfilesDirectoryIsRejected() {
    HermesSessions sessions = sessions(new FakeContainer());

    assertThrows(IllegalArgumentException.class,
        () -> sessions.list(HOST, CONTAINER, "../../etc", 200, 0));
    assertThrows(IllegalArgumentException.class,
        () -> sessions.readMessages(HOST, CONTAINER, "a/b", "s1"));
  }
}
