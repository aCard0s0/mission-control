package missioncontrol.framework.claudecode;

import static missioncontrol.framework.claudecode.LocalContainer.HOST;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Random;
import missioncontrol.agents.api.FileContentDto;
import missioncontrol.agents.api.FileListingDto;
import missioncontrol.agents.api.FileWrittenDto;
import missioncontrol.framework.ResourceConflictException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code files.js}, really run: what it serves, and everything it has to refuse. */
class ClaudeCodeFilesTest {

  private static final String LOGIN = "/data/profiles/ops/.credentials.json";

  @TempDir
  Path root;

  private LocalContainer container;
  private ClaudeCodeFiles files;

  @BeforeEach
  void aSharedFolderBesideAnAgentsLogin() throws IOException {
    container = new LocalContainer(root);
    files = new ClaudeCodeFiles(new ClaudeCodeContainer(container));
    Files.createDirectories(container.file("/data/workspace"));
    container.write(LOGIN, "the login");
    container.write("/data/profiles/ops/settings.json", "{}");
  }

  private FileWrittenDto write(String path, String content) {
    return files.write(HOST, "c1", path, content.getBytes(StandardCharsets.UTF_8), null, null);
  }

  private FileContentDto read(String path) {
    return files.read(HOST, "c1", path, 0, 65_536);
  }

  private void link(String link, String target) throws IOException {
    Files.createSymbolicLink(container.file("/data/workspace/" + link), Path.of(target));
  }

  /** Every operation on a path, each of which has to refuse it. */
  private void assertRefusedEverywhere(String path) throws IOException {
    write("mine.txt", "mine");
    assertRefused(path,
        () -> files.move(HOST, "c1", path, "taken", true),
        () -> files.move(HOST, "c1", "mine.txt", path, true),
        () -> files.delete(HOST, "c1", path, true));
    assertRefusedThrough(path);
    assertEquals("mine", container.read("/data/workspace/mine.txt"));
  }

  /** The operations that follow a link: the other two take it for what it is. */
  private void assertRefusedThrough(String link) throws IOException {
    assertRefused(link,
        () -> read(link),
        () -> files.list(HOST, "c1", link),
        () -> write(link, "x"));
    assertEquals("the login", container.read(LOGIN));
  }

  private void assertRefused(String path, Runnable... attempts) {
    List<Runnable> operations = List.of(attempts);
    for (int i = 0; i < operations.size(); i++) {
      Runnable operation = operations.get(i);
      assertThrows(IllegalArgumentException.class, operation::run, "operation " + i + " on " + path);
    }
  }

  // ── reading and writing ────────────────────────────────────────────────────

  @Test
  void aFileIsWrittenWithItsFoldersAndReadBackAsItWas() throws IOException {
    FileWrittenDto written = write("board/open/one.md", "# Tâche ✓\r\n\n");

    assertEquals("/data/workspace/board/open/one.md", written.path());
    assertEquals("0644", written.mode());
    FileContentDto read = read("/data/workspace/board/open/one.md");
    assertEquals("# Tâche ✓\r\n\n", read.content());
    assertEquals("utf8", read.encoding());
    assertEquals(written.sha256(), read.sha256());
    assertEquals(written.size(), read.size());
    assertFalse(read.truncated());
    // no temporary file stays beside it
    assertEquals(List.of("one.md"), files.list(HOST, "c1", "board/open").entries().stream()
        .map(FileListingDto.Entry::name).toList());
  }

  @Test
  void bytesThatAreNotTextSurviveUnchanged() {
    byte[] bytes = new byte[200_000];
    new Random(7).nextBytes(bytes);

    files.write(HOST, "c1", "blob", bytes, null, null);
    FileContentDto read = files.read(HOST, "c1", "blob", 0, 200_000);

    assertEquals("base64", read.encoding());
    assertArrayEquals(bytes, Base64.getDecoder().decode(read.content()));
  }

  @Test
  void aLongTextIsReadInPartsWithoutBreakingACharacter() {
    String text = "é".repeat(50);
    write("long.txt", text);

    StringBuilder whole = new StringBuilder();
    long offset = 0;
    FileContentDto part;
    do {
      part = files.read(HOST, "c1", "long.txt", offset, 7);
      assertEquals("utf8", part.encoding());
      whole.append(part.content());
      offset = part.offset() + part.length();
    } while (part.truncated());

    assertEquals(text, whole.toString());
    assertEquals("", files.read(HOST, "c1", "long.txt", 5_000, 7).content());
  }

  @Test
  void theModeIsKeptUnlessAnotherIsAskedFor() throws IOException {
    files.write(HOST, "c1", "desk.sh", "one".getBytes(StandardCharsets.UTF_8), "0755", null);
    assertEquals("0755", write("desk.sh", "two").mode());
    assertEquals("0600", files.write(HOST, "c1", "desk.sh", new byte[0], "600", null).mode());
    assertEquals(PosixFilePermissions.fromString("rw-------"),
        Files.getPosixFilePermissions(container.file("/data/workspace/desk.sh")));
  }

  @Test
  void aWriteThatExpectsOtherContentIsAConflict() {
    String first = write("plan.md", "one").sha256();
    files.write(HOST, "c1", "plan.md", "two".getBytes(StandardCharsets.UTF_8), null, first);

    assertThrows(ResourceConflictException.class, () -> files.write(
        HOST, "c1", "plan.md", "three".getBytes(StandardCharsets.UTF_8), null, first));
    assertThrows(ResourceConflictException.class, () -> files.write(
        HOST, "c1", "new.md", "three".getBytes(StandardCharsets.UTF_8), null, first));
    assertEquals("two", read("plan.md").content());
  }

  @Test
  void movingAndDeletingAskBeforeTheyDestroy() throws IOException {
    write("a/one.md", "one");
    write("b/two.md", "two");

    assertThrows(ResourceConflictException.class,
        () -> files.move(HOST, "c1", "a/one.md", "b/two.md", false));
    assertThrows(ResourceConflictException.class, () -> files.move(HOST, "c1", "a/one.md", "b", true));
    assertThrows(ResourceConflictException.class, () -> files.delete(HOST, "c1", "a", false));
    assertThrows(IllegalArgumentException.class, () -> files.move(HOST, "c1", "a", "a/deeper", false));

    assertEquals("/data/workspace/b/two.md", files.move(HOST, "c1", "a/one.md", "b/two.md", true).path());
    assertEquals("one", read("b/two.md").content());
    files.move(HOST, "c1", "b", "done/b", false);
    files.delete(HOST, "c1", "done", true);
    files.delete(HOST, "c1", "a", false);
    assertEquals(List.of(), files.list(HOST, "c1", "").entries());
  }

  @Test
  void whatIsNotThereIsNotFound() {
    assertThrows(NoSuchElementException.class, () -> read("ghost"));
    assertThrows(NoSuchElementException.class, () -> files.list(HOST, "c1", "ghost"));
    assertThrows(NoSuchElementException.class, () -> files.delete(HOST, "c1", "ghost", true));
    assertThrows(NoSuchElementException.class, () -> files.move(HOST, "c1", "ghost", "x", true));
  }

  @Test
  void theSharedFolderItselfStays() {
    assertThrows(IllegalArgumentException.class, () -> files.delete(HOST, "c1", "/data/workspace", true));
    assertThrows(IllegalArgumentException.class, () -> files.move(HOST, "c1", ".", "x", true));
    assertThrows(IllegalArgumentException.class, () -> write("/data/workspace", "x"));
    assertThrows(IllegalArgumentException.class, () -> read("/data/workspace"), "a folder is not a file");
  }

  // ── staying inside ─────────────────────────────────────────────────────────

  @ParameterizedTest
  @ValueSource(strings = {
      "../profiles/ops/settings.json", "/data/profiles/ops/settings.json", "/etc/passwd",
      "a/../../profiles/ops/settings.json", "/data/workspace/../profiles/ops/settings.json",
      "/data/workspace-other/x"})
  void aPathThatLeavesTheFolderIsRefused(String path) throws IOException {
    assertRefusedEverywhere(path);
  }

  @Test
  void aLinkThatLeavesTheFolderIsRefusedAsAFileAndAsAParent() throws IOException {
    link("settings", container.file("/data/profiles/ops/settings.json").toString());
    link("ops", container.file("/data/profiles/ops").toString());
    link("up", "../profiles");
    link("dangling", container.file("/data/profiles/ops/new.json").toString());

    assertRefusedThrough("settings");
    assertRefusedThrough("ops");
    assertRefusedEverywhere("ops/settings.json");
    assertRefusedEverywhere("ops/not-there-yet.json");
    assertRefusedEverywhere("up/ops/settings.json");
    // a write through it would make the file it points at
    assertRefusedThrough("dangling");
    assertFalse(Files.exists(container.file("/data/profiles/ops/new.json")));
  }

  @Test
  void aLinkThatStaysInsideIsFollowed() throws IOException {
    write("board/one.md", "one");
    link("current", "board");

    assertEquals("one", read("current/one.md").content());
    write("current/two.md", "two");
    assertEquals("two", container.read("/data/workspace/board/two.md"));
  }

  @Test
  void aLinkIsDeletedMovedAndReplacedItselfAndNotWhatItLeadsTo() throws IOException {
    write("board/one.md", "one");
    write("new.md", "new");
    link("current", "board");
    link("login", container.file(LOGIN).toString());
    link("broken", "nowhere");

    files.move(HOST, "c1", "current", "latest", false);
    assertEquals("one", read("latest/one.md").content());
    assertThrows(ResourceConflictException.class, () -> files.move(HOST, "c1", "new.md", "login", false));
    files.move(HOST, "c1", "new.md", "login", true);
    assertEquals("new", read("login").content());
    files.delete(HOST, "c1", "latest", true);
    files.delete(HOST, "c1", "broken", false);

    assertEquals(List.of("board", "login"), files.list(HOST, "c1", "").entries().stream()
        .map(FileListingDto.Entry::name).toList());
    assertEquals("one", container.read("/data/workspace/board/one.md"));
    assertEquals("the login", container.read(LOGIN));
  }

  @Test
  void aSharedFolderReplacedByALinkServesNothing() throws IOException {
    // an agent owns the folder's parent, so it can do this
    Files.delete(container.file("/data/workspace"));
    Files.createSymbolicLink(container.file("/data/workspace"), container.file("/data/profiles"));

    assertThrows(IllegalArgumentException.class, () -> read("ops/settings.json"));
    assertThrows(IllegalArgumentException.class, () -> write("ops/settings.json", "x"));
  }

  // ── credentials ────────────────────────────────────────────────────────────

  @ParameterizedTest
  @ValueSource(strings = {
      ".credentials.json", ".claude.json", ".claude.json.backup.1735000000000", ".env", ".env.local",
      ".api-key", "repo/.env", ".env/inside", "repo/.CREDENTIALS.JSON"})
  void aCredentialFileIsRefusedWhereverItIsAndWhateverIsDoneWithIt(String path) throws IOException {
    // there already, as a project's own .env is
    container.write("/data/workspace/" + path, "KEY=value");

    assertRefusedEverywhere(path);
    assertEquals("KEY=value", container.read("/data/workspace/" + path));
  }

  @Test
  void aCredentialFileCannotBeReachedUnderAnotherName() throws IOException {
    container.write("/data/workspace/repo/.env", "KEY=value");
    link("notes.txt", "repo/.env");
    link("login.txt", container.file(LOGIN).toString());

    assertRefusedThrough("notes.txt");
    assertRefusedThrough("login.txt");
    // nor by taking the folder around it
    assertThrows(IllegalArgumentException.class, () -> files.move(HOST, "c1", "repo", "other", false));
    assertThrows(IllegalArgumentException.class, () -> files.delete(HOST, "c1", "repo", true));
    // a listing may say it is there
    assertEquals(List.of(".env"), files.list(HOST, "c1", "repo").entries().stream()
        .map(FileListingDto.Entry::name).toList());
  }
}
