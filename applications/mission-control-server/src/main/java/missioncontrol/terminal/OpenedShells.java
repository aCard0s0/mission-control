package missioncontrol.terminal;

import static missioncontrol.docker.ContainerIds.shortId;

import com.github.dockerjava.api.exception.NotFoundException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import missioncontrol.docker.DockerExecService;
import missioncontrol.framework.ContainerNotRunningException;
import missioncontrol.hosts.HostService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The shells the web terminal started, and their end.
 *
 * <p>The daemon has no way to end an exec, and a shell does not notice that nobody is attached to it
 * any more. So each gets a mark of its own in its environment and a row in SQLite before it starts,
 * and is ended by that mark from inside its container. The row goes only once the shell is known to
 * be gone. One that a server left behind, however that server ended, is found by the next.
 *
 * <p>Only what an exec started itself (parent 0) and what carries the mark is signalled: not a
 * headless run, not a {@code docker exec} of somebody else, and not what was detached from a shell.
 */
@Component
class OpenedShells {

  private static final Logger log = LoggerFactory.getLogger(OpenedShells.class);

  static final String MARK = "MC_TERMINAL";

  /** {@code $1} is the mark. Asks first, and answers 0 once there is no such shell. */
  private static final String END = """
      mine() {
        for p in /proc/[0-9]*; do
          grep -q '^PPid:.0$' $p/status 2>/dev/null \\
            && tr '\\0' '\\n' <$p/environ 2>/dev/null | grep -qx "$1" && echo ${p#/proc/}
        done
      }
      for signal in HUP KILL; do
        shells=$(mine "$1")
        [ -n "$shells" ] || exit 0
        kill -s $signal $shells 2>/dev/null
        sleep 1
      done
      [ -z "$(mine "$1")" ]""";

  private record Shell(String id, String hostId, String containerId, String user) {}

  private final JdbcTemplate jdbc;
  private final DockerExecService exec;
  private final HostService hosts;
  private final Executor executor;

  /** In use by this process, so not left behind. */
  private final Set<String> open = ConcurrentHashMap.newKeySet();
  private final Map<String, CompletableFuture<Void>> ending = new ConcurrentHashMap<>();

  @Autowired
  OpenedShells(JdbcTemplate jdbc, DockerExecService exec, HostService hosts) {
    // a thread each, since one host that does not answer must not hold up the others
    this(jdbc, exec, hosts, Executors.newVirtualThreadPerTaskExecutor());
  }

  OpenedShells(JdbcTemplate jdbc, DockerExecService exec, HostService hosts, Executor executor) {
    this.jdbc = jdbc;
    this.exec = exec;
    this.hosts = hosts;
    this.executor = executor;
  }

  /** Notes a shell that is about to start, and answers what to start it with. */
  String opening(String hostId, String containerId, String user) {
    String id = UUID.randomUUID().toString();
    open.add(id);
    jdbc.update("INSERT INTO terminal_shells (id, host_id, container_id, user) VALUES (?,?,?,?)",
        id, hostId, containerId, user);
    return id;
  }

  /** Ends a shell this process opened, without waiting for it. Never throws: it is one step of a
   *  teardown, and what follows that must not depend on the database. */
  void end(String id) {
    open.remove(id);
    try {
      shells().stream().filter(shell -> shell.id().equals(id)).forEach(this::endSoon);
    } catch (DataAccessException e) {
      log.warn("a terminal shell is left to the next sweep: {}", e.getMessage());
    }
  }

  /** Ends what no terminal here is attached to: left by a server before, or not ended until now. */
  void endLeftovers() {
    shells().stream().filter(shell -> !open.contains(shell.id())).forEach(this::endSoon);
  }

  /** Gives what is being ended a moment. What does not make it is a leftover of the next start. */
  void await(Duration wait) {
    try {
      CompletableFuture.allOf(ending.values().toArray(new CompletableFuture<?>[0]))
          .get(wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception late) {
      log.debug("{} terminal shell(s) still ending", ending.size());
    }
  }

  private List<Shell> shells() {
    return jdbc.query("SELECT * FROM terminal_shells", (rs, n) -> new Shell(rs.getString("id"),
        rs.getString("host_id"), rs.getString("container_id"), rs.getString("user")));
  }

  private void endSoon(Shell shell) {
    CompletableFuture<Void> done = new CompletableFuture<>();
    if (ending.putIfAbsent(shell.id(), done) != null) return;
    executor.execute(() -> {
      try {
        if (isGone(shell)) jdbc.update("DELETE FROM terminal_shells WHERE id = ?", shell.id());
      } catch (RuntimeException unreachable) {
        log.debug("a terminal shell in {} is not ended yet: {}", shortId(shell.containerId()), unreachable.getMessage());
      } finally {
        ending.remove(shell.id());
        done.complete(null);
      }
    });
  }

  private boolean isGone(Shell shell) {
    try {
      return exec.runAsUser(hosts.ref(shell.hostId()), shell.containerId(), shell.user(),
          List.of("sh", "-c", END, "_", MARK + "=" + shell.id()), "end a terminal shell",
          false, false, Duration.ofSeconds(10)).exitCode() == 0;
    } catch (NotFoundException | NoSuchElementException removed) {
      return true;   // the container, or the host it was on
    } catch (ContainerNotRunningException stopped) {
      // a stopped container has no processes; a paused one has them all, and refuses the same way
      return !String.valueOf(stopped.getCause()).contains("paused");
    }
  }
}
