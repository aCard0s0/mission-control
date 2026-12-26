package missioncontrol.terminal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import missioncontrol.docker.DockerClients;
import missioncontrol.docker.DockerExecService;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.hosts.HostService;
import missioncontrol.support.SqliteTestDatabase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Which processes are ended, in a container this test creates and removes. Shells started detached
 * are what a killed server leaves: they have a terminal, and nobody on the other side of it.
 */
@Tag("docker")
class OpenedShellsAcceptanceTest {

  private static final String IMAGE = "node:24-slim";
  private static final String NAME = "mc-shells-it-" + UUID.randomUUID().toString().substring(0, 8);

  private static boolean started;

  @BeforeAll
  static void start() throws Exception {
    assumeTrue(run("docker", "version").code() == 0, "no reachable Docker daemon");
    assumeTrue(run("docker", "image", "inspect", IMAGE).code() == 0
        || run("docker", "pull", IMAGE).code() == 0, "cannot pull " + IMAGE);
    assertEquals(0, run("docker", "run", "--detach", "--rm", "--network", "none", "--name", NAME, IMAGE,
        "sleep", "600").code());
    started = true;
  }

  @AfterAll
  static void remove() throws Exception {
    if (started) run("docker", "rm", "--force", NAME);
  }

  private record Ran(int code, String out) {}

  private static Ran run(String... command) throws Exception {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(3, TimeUnit.MINUTES));
    return new Ran(process.exitValue(), out);
  }

  private static void shell(String mark, String... command) throws Exception {
    List<String> argv = new ArrayList<>(List.of("docker", "exec", "--detach", "--tty", "--user", "node"));
    if (mark != null) argv.addAll(List.of("--env", OpenedShells.MARK + "=" + mark));
    argv.add(NAME);
    argv.addAll(List.of(command));
    Ran ran = run(argv.toArray(new String[0]));
    assertEquals(0, ran.code(), ran.out());
  }

  private static long count(String commandLine) throws Exception {
    return run("docker", "exec", NAME, "sh", "-c",
        "for p in /proc/[0-9]*; do tr '\\0' ' ' <$p/cmdline 2>/dev/null; echo; done").out().lines()
        .filter(line -> line.strip().equals(commandLine)).count();
  }

  @Test
  void theNextServerEndsTheShellsOfTheOneBeforeAndNothingElse() throws Exception {
    HostService hosts = mock(HostService.class);
    when(hosts.ref("dh")).thenReturn(new DockerHostRef("dh", "unix:///var/run/docker.sock"));
    DockerExecService exec = new DockerExecService(new DockerClients());
    try (SqliteTestDatabase database = SqliteTestDatabase.open()) {
      OpenedShells before = new OpenedShells(database.jdbc(), exec, hosts);
      shell(before.opening("dh", NAME, "node"), "bash", "-i");
      shell(before.opening("dh", NAME, "node"), "bash", "-ic", "sleep 1111; true");
      // stops at nothing: only the second signal ends it
      shell(before.opening("dh", NAME, "node"), "bash", "-c", "trap '' HUP; while :; do sleep 1; done");
      shell(before.opening("dh", NAME, "node"), "bash", "-ic", "setsid nohup sleep 2222 >/dev/null 2>&1 & sleep 1");
      shell(null, "bash", "-i");
      shell(null, "sleep", "3333");
      Thread.sleep(2_000);
      assertEquals(List.of(2L, 1L, 1L, 1L),
          List.of(count("bash -i"), count("sleep 1111"), count("sleep 2222"), count("sleep 3333")));

      OpenedShells next = new OpenedShells(database.jdbc(), exec, hosts);
      next.endLeftovers();
      next.await(Duration.ofSeconds(20));

      assertEquals(0, database.jdbc().queryForObject("SELECT COUNT(*) FROM terminal_shells", Integer.class));
      assertEquals(1, count("bash -i"), "that of somebody else");
      assertEquals(0, count("sleep 1111"), "the program in front of a shell goes with it");
      assertEquals(0, count("bash -c trap '' HUP; while :; do sleep 1; done"));
      assertEquals(1, count("sleep 2222"), "what was detached goes on");
      assertEquals(1, count("sleep 3333"));
    }
  }
}
