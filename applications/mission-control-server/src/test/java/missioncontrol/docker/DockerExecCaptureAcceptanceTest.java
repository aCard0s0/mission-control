package missioncontrol.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import missioncontrol.docker.DockerExecService.Captured;
import missioncontrol.framework.DockerHostRef;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@code POST …/exec}'s command, in a container this test creates and removes. A stubbed daemon
 * cannot say whether a process is really dead or whether a program really saw its input end.
 */
@Tag("docker")
class DockerExecCaptureAcceptanceTest {

  /** What {@code deploy/claude-code} builds on; it has GNU {@code timeout}. */
  private static final String IMAGE = "node:24-slim";
  private static final DockerHostRef HOST = new DockerHostRef("dh-it", "unix:///var/run/docker.sock");
  private static final String NAME = "mc-exec-it-" + UUID.randomUUID().toString().substring(0, 8);

  private static DockerClients clients;
  private static DockerExecService exec;

  @BeforeAll
  static void start() throws Exception {
    assumeTrue(docker("version") == 0, "no reachable Docker daemon");
    assumeTrue(docker("image", "inspect", IMAGE) == 0 || docker("pull", IMAGE) == 0, "cannot pull " + IMAGE);
    assertEquals(0, docker("run", "--detach", "--rm", "--network", "none", "--name", NAME, IMAGE,
        "sleep", "600"));
    clients = new DockerClients();
    exec = new DockerExecService(clients);
  }

  @AfterAll
  static void remove() throws Exception {
    if (exec != null) docker("rm", "--force", NAME);
  }

  private static int docker(String... args) throws Exception {
    List<String> command = new java.util.ArrayList<>(List.of("docker"));
    command.addAll(Arrays.asList(args));
    Process process = new ProcessBuilder(command)
        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    assertTrue(process.waitFor(3, TimeUnit.MINUTES));
    return process.exitValue();
  }

  private static Captured run(int seconds, String stdin, String... command) {
    return exec.capture(HOST, NAME, "node", List.of(command), null,
        stdin == null ? null : stdin.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(seconds));
  }

  @Test
  void aCommandAnswersWithItsOutputAndItsOwnExitCode() {
    Captured result = exec.capture(HOST, NAME, "node",
        List.of("sh", "-c", "pwd; id -un; echo oops >&2; exit 3"), "/tmp", null, Duration.ofSeconds(10));

    assertEquals(3, result.exitCode());
    assertEquals("/tmp\nnode\n", result.stdout());
    assertEquals("oops\n", result.stderr());
    assertFalse(result.timedOut() || result.truncated());
  }

  @Test
  void noShellReadsTheArguments() {
    assertEquals("$HOME; `id` *\n", run(10, null, "echo", "$HOME; `id` *").stdout());
  }

  @Test
  void aTimeoutKillsTheWholeCommandAndKeepsWhatItPrinted() {
    // the marker is an argument only these processes have; one of them ignores the polite signal
    String marker = "31" + (int) (Math.random() * 1_000_000);
    Captured result = run(1, null, "sh", "-c",
        "echo started; (trap '' TERM; sleep " + marker + "; sleep " + marker + ") & sleep " + marker);

    assertTrue(result.timedOut());
    assertEquals("started\n", result.stdout());
    assertEquals("", run(10, null, "sh", "-c",
        "for p in /proc/[0-9]*; do tr '\\0' ' ' < $p/cmdline 2>/dev/null | grep -x 'sleep " + marker
            + " '; done; true").stdout(), "still running");
  }

  @Test
  void aCommandThatExitsWith124ByItselfDidNotTimeOut() {
    Captured result = run(30, null, "sh", "-c", "exit 124");

    assertEquals(124, result.exitCode());
    assertFalse(result.timedOut());
  }

  @Test
  void inputEndsAfterItsLastByte() {
    // `cat` and `wc` read to the end: without one they would run into the timeout
    Captured result = run(10, "tâche\nno newline at the end", "cat");

    assertEquals("tâche\nno newline at the end", result.stdout());
    assertFalse(result.timedOut());
    assertEquals("0", run(10, "", "wc", "-c").stdout().trim());
    assertEquals(7, run(10, "x", "sh", "-c", "cat >/dev/null; exit 7").exitCode());
  }

  @Test
  void outputIsCutAtACharacterAndTheCommandStillFinishes() {
    // three bytes a character, so 32 KB falls inside one
    Captured result = run(20, null, "node", "-e",
        "process.stdout.write('€'.repeat(400000), () => process.exit(5))");

    assertTrue(result.truncated());
    assertEquals(5, result.exitCode());
    assertEquals("€".repeat(32 * 1024 / 3), result.stdout());
  }

  @Test
  void aChildLeftInTheBackgroundDoesNotHoldTheAnswerForever() {
    Captured result = run(20, null, "sh", "-c", "sleep 60 & echo done");

    assertEquals("done\n", result.stdout());
    assertTrue(result.durationMs() < 15_000, "took " + result.durationMs() + " ms");
  }

  @Test
  void aProgramThatIsNotThereIsAnAnswerAndAFolderIsAMistake() {
    Captured missing = run(10, null, "no-such-program");
    assertEquals(127, missing.exitCode());
    assertTrue(missing.stderr().contains("no-such-program"), missing.stderr());

    // not there, a file, and one that this user may not enter
    for (String cwd : List.of("/no/such/folder", "/etc/passwd", "/root", "tmp")) {
      IllegalArgumentException nowhere = assertThrows(IllegalArgumentException.class,
          () -> exec.capture(HOST, NAME, "node", List.of("true"), cwd, "in".getBytes(StandardCharsets.UTF_8),
              Duration.ofSeconds(10)), cwd);
      assertTrue(nowhere.getMessage().startsWith("cwd ") && nowhere.getMessage().endsWith(cwd), nowhere.getMessage());
    }
  }
}
