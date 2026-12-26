package missioncontrol.docker;

import missioncontrol.framework.ContainerExec;

import missioncontrol.framework.ContainerNotRunningException;
import missioncontrol.framework.DockerHostRef;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import missioncontrol.framework.UpstreamUnavailableException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;

/** Bounded non-interactive {@code docker exec} with argument-safe failures. */
@Service
public class DockerExecService implements ContainerExec {

  /** How long past the caller's wait a command may run — see {@link #boundedInContainer}. */
  private static final int KILL_GRACE_SECONDS = 5;

  /** What {@code timeout} exits with after the TERM, and after the KILL. */
  private static final int TIMED_OUT = 124;
  private static final int KILLED = 137;

  /**
   * {@code $1} is the grace, {@code $2} the limit, {@code $3} the folder to run in or empty,
   * {@code $4} what to answer when there is no such folder, the rest the command. The folder is
   * entered here and not by the daemon, which reports a missing one like a missing program. {@code timeout} leads the
   * group everything runs in, and is done as soon as the command itself is: a child that ignored
   * the TERM would outlive both. So once it reports a timeout, what is left of the group gets the
   * same grace and then no choice. The detour over descriptor 3 is for {@code &}, which would
   * otherwise give the command an empty input.
   */
  private static final String CAPTURE = """
      grace="$1"; limit="$2"; cwd="$3"; nowhere="$4"; shift 4
      if [ -n "$cwd" ]; then cd -- "$cwd" 2>/dev/null || { printf %s "$nowhere"; exit 1; }; fi
      exec 3<&0
      timeout -k "$grace" "$limit" "$@" <&3 3<&- &
      group=$!
      wait $group; code=$?
      if [ $code -eq 124 ] || [ $code -eq 137 ]; then
        while [ "$grace" -gt 0 ] && kill -s 0 -- "-$group" 2>/dev/null; do sleep 1; grace=$((grace - 1)); done
        kill -s KILL -- "-$group" 2>/dev/null
      fi
      exit $code""";

  private final DockerClients clients;

  public DockerExecService(DockerClients clients) {
    this.clients = clients;
  }

  public ExecResult run(
      DockerHostRef host,
      String containerId,
      List<String> command,
      String operation,
      boolean check,
      boolean sensitive,
      Duration timeout) {
    return runAsUser(host, containerId, null, command, operation, check, sensitive, timeout);
  }

  /** Runs a bounded exec as a specific container user. A null/blank user keeps
   * Docker's default user; Hermes profile mutations pass {@code hermes} so
   * files remain readable by the supervised gateway processes. */
  public ExecResult runAsUser(
      DockerHostRef host,
      String containerId,
      String user,
      List<String> command,
      String operation,
      boolean check,
      boolean sensitive,
      Duration timeout) {
    return runAsUser(host, containerId, user, command, operation, check, sensitive, timeout, null);
  }

  /**
   * As {@link #runAsUser(DockerHostRef, String, String, List, String, boolean, boolean,
   * Duration)}, with {@code stdin} fed to the command over the attached stream.
   *
   * <p>This is how a file body larger than one argument reaches the container: Linux caps a
   * single argv word at 131071 bytes, and the daemon refuses the exec outright past it. The
   * command has to read <em>exactly</em> the bytes it is given ({@code head -c "$n"}), because
   * the transport never half-closes the hijacked connection — a reader that waits for EOF
   * waits for the timeout instead.
   */
  public ExecResult runAsUser(
      DockerHostRef host,
      String containerId,
      String user,
      List<String> command,
      String operation,
      boolean check,
      boolean sensitive,
      Duration timeout,
      byte[] stdin) {
    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    Ended ended = attach(host, containerId, user, boundedInContainer(command, timeout),
        operation, sensitive, timeout, stdin, stdout::writeBytes, stderr::writeBytes);
    if (!ended.finished()) {
      throw new UpstreamUnavailableException(operation + " timed out after "
          + Math.max(1, timeout.toSeconds()) + "s" + where(host, containerId));
    }
    String out = stdout.toString(StandardCharsets.UTF_8);
    String err = stderr.toString(StandardCharsets.UTF_8);
    if (ended.exitCode() == null) {
      // the daemon has no exit status for this exec — it never completed, or the
      // inspection raced it. Treating that as 0 tells every caller the command
      // succeeded, which for a config write or a profile delete means reporting a
      // mutation that may not have happened.
      if (check) throw new UpstreamUnavailableException(operation + " exit status unavailable");
      return new ExecResult(EXIT_STATUS_UNAVAILABLE, out, err);
    }
    int exitCode = ended.exitCode();
    if (check && exitCode != 0) {
      throw commandFailure(operation, exitCode, sensitive, out, err);
    }
    return new ExecResult(exitCode, out, err);
  }

  /**
   * What a command somebody asked for left behind, whatever became of it.
   *
   * @param exitCode  the command's own, or {@link #EXIT_STATUS_UNAVAILABLE}
   * @param truncated whether either stream was longer than what is kept of it
   */
  public record Captured(int exitCode, String stdout, String stderr, boolean truncated,
      boolean timedOut, long durationMs) {}

  /**
   * Runs a command for its output rather than its effect on this application: a failure or a
   * timeout is an answer, with what was printed until then. {@code stdin} is closed after the
   * last byte, unlike in {@link #runAsUser}, because this command was not written for that.
   *
   * @throws IllegalArgumentException when {@code cwd} is no folder the user can enter
   *
   * <p>ponytail: what is killed at the limit is the process group. A command that puts a child in
   * a session of its own ({@code setsid}) leaves that child running; a cgroup per exec would
   * catch it, and the daemon offers none.
   */
  public Captured capture(DockerHostRef host, String containerId, String user, List<String> command,
      String cwd, byte[] stdin, Duration limit) {
    if (cwd != null && !cwd.startsWith("/")) {
      throw new IllegalArgumentException("cwd must be an absolute path: " + cwd);
    }
    // new each time, so that no command can have printed it by chance
    String nowhere = "no such folder " + UUID.randomUUID();
    List<String> argv = new ArrayList<>(List.of("sh", "-c", CAPTURE, "_",
        String.valueOf(KILL_GRACE_SECONDS), String.valueOf(limit.toSeconds()),
        cwd == null ? "" : cwd, nowhere));
    if (stdin != null) {
      argv.addAll(List.of("sh", "-c", "n=$1; shift; head -c \"$n\" | \"$@\"", "_",
          String.valueOf(stdin.length)));
    }
    argv.addAll(command);
    CappedText stdout = new CappedText();
    CappedText stderr = new CappedText();
    long start = System.nanoTime();
    Ended ended = attach(host, containerId, user, argv.toArray(new String[0]), "command", true,
        limit.plusSeconds(3 * KILL_GRACE_SECONDS), stdin, stdout::add, stderr::add);
    long tookMs = (System.nanoTime() - start) / 1_000_000;
    if (stdout.text().equals(nowhere)) {
      throw new IllegalArgumentException("cwd is not a folder that " + user + " can enter: " + cwd);
    }
    int exitCode = ended.exitCode() == null ? EXIT_STATUS_UNAVAILABLE : ended.exitCode();
    // 124 and 137 are what `timeout` answers with, and what any command may: only the clock tells
    boolean timedOut = !ended.finished()
        || (exitCode == TIMED_OUT || exitCode == KILLED) && tookMs >= limit.toMillis();
    return new Captured(exitCode, stdout.text(), stderr.text(),
        stdout.truncated() || stderr.truncated(), timedOut, tookMs);
  }

  /** The start of a stream that may never end: the rest is read, so the command is not held up. */
  private static final class CappedText {
    private static final int MAX_BYTES = 32 * 1024;
    private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
    private boolean truncated;

    synchronized void add(byte[] chunk) {
      int room = Math.min(chunk.length, MAX_BYTES - kept.size());
      kept.write(chunk, 0, room);
      truncated |= room < chunk.length;
    }

    synchronized boolean truncated() {
      return truncated;
    }

    synchronized String text() {
      String text = kept.toString(StandardCharsets.UTF_8);
      // a character the cap fell in the middle of
      return truncated && text.endsWith("\uFFFD") ? text.substring(0, text.length() - 1) : text;
    }
  }

  /** @param exitCode null when the daemon has none, and when the wait ended first */
  private record Ended(boolean finished, Integer exitCode) {}

  /** One exec, attached until it ends or {@code wait} does. Failures of the daemon are translated
   *  here; what an exit code means is the caller's. */
  private Ended attach(DockerHostRef host, String containerId, String user,
      String[] argv, String operation, boolean sensitive, Duration wait, byte[] stdin,
      Consumer<byte[]> stdout, Consumer<byte[]> stderr) {
    // streaming: an exec attach is silent for as long as the command runs, so a socket
    // timeout here would cap every caller's budget at the transport's ceiling
    DockerClient client = clients.streamingForUrl(host.url());
    ExecCreateCmdResponse exec;
    try {
      var create = client.execCreateCmd(containerId)
          .withAttachStdout(true)
          .withAttachStderr(true)
          .withAttachStdin(stdin != null)
          .withCmd(argv);
      if (user != null && !user.isBlank()) create.withUser(user);
      exec = create.exec();
    } catch (ConflictException notRunning) {
      // The daemon refuses an exec in a container that is not running. Translated here so
      // callers can recognise the case without importing docker-java: the sensitive wrap
      // below would otherwise flatten it into an opaque 503, and an untranslated one made
      // the agents package depend on this client's exception hierarchy.
      throw new ContainerNotRunningException(
          operation + " needs a running container: " + containerId, notRunning);
    } catch (RuntimeException e) {
      if (sensitive) throw new UpstreamUnavailableException(operation + " failed", e);
      throw e;
    }

    ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
      @Override
      public void onNext(Frame frame) {
        if (frame.getPayload() == null) return;
        if (frame.getStreamType() == StreamType.STDERR) stderr.accept(frame.getPayload());
        else stdout.accept(frame.getPayload());
      }
    };

    boolean finished;
    try {
      var start = client.execStartCmd(exec.getId());
      if (stdin != null) start.withStdIn(new ByteArrayInputStream(stdin));
      finished = start.exec(callback)
          .awaitCompletion(Math.max(1, wait.toMillis()), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new UpstreamUnavailableException(operation + " interrupted" + where(host, containerId), e);
    } catch (RuntimeException e) {
      if (sensitive) throw new UpstreamUnavailableException(operation + " failed", e);
      // awaitCompletion rethrows whatever broke the stream (via throwFirstError), wrapping a
      // checked cause such as SocketTimeoutException in a bare RuntimeException. Left alone
      // that reaches the advice's catch-all as a 500 — reporting the daemon going away as a
      // Mission Control defect, complete with a stack trace at ERROR.
      if (isTransportFailure(e)) {
        throw new UpstreamUnavailableException(
            operation + " lost its connection to the daemon" + where(host, containerId), e);
      }
      throw e;
    } finally {
      try {
        callback.close();
      } catch (Exception ignored) { }
    }
    if (!finished) return new Ended(false, null);
    try {
      return new Ended(true, client.inspectExecCmd(exec.getId()).exec().getExitCode());
    } catch (RuntimeException e) {
      if (sensitive) throw new UpstreamUnavailableException(operation + " failed", e);
      throw e;
    }
  }

  /**
   * Which container and host, for a failure that would otherwise name neither. Never the
   * argv: a command line carries values — a key being set, a prompt — and this text reaches
   * the log and the response body.
   */
  private static String where(DockerHostRef host, String containerId) {
    return " in " + ContainerIds.shortId(containerId) + " on " + host.id();
  }

  /**
   * {@code command} behind coreutils {@code timeout}, so the container stops it once we stop
   * waiting. The daemon has no call that cancels an exec: a command we gave up on ran to the
   * end, and a poll that kept timing out kept adding one more. A create dialog asking for
   * {@code hermes status} every three seconds left a 2 GB container running over a hundred of
   * them, OOM-killing at random, and its {@code hermes profile create} timed out behind them.
   *
   * <p>A few seconds past the wait, so the caller still reads "timed out" rather than the exit
   * code {@code timeout} answers with; {@code -k} follows with SIGKILL for a command that
   * ignores the TERM. Every exec here targets a Hermes image, which ships GNU coreutils.
   */
  static String[] boundedInContainer(List<String> command, Duration timeout) {
    String grace = String.valueOf(KILL_GRACE_SECONDS);
    String limit = String.valueOf(Math.max(1, timeout.toSeconds()) + KILL_GRACE_SECONDS);
    List<String> argv = new ArrayList<>(List.of("timeout", "-k", grace, limit));
    argv.addAll(command);
    return argv.toArray(new String[0]);
  }

  /** True for a failure that is the connection breaking rather than a defect in this code. */
  static boolean isTransportFailure(Throwable e) {
    for (Throwable cause = e; cause != null; cause = cause.getCause()) {
      if (cause instanceof java.io.IOException
          || cause instanceof com.github.dockerjava.api.exception.DockerException
          || cause instanceof com.github.dockerjava.api.exception.DockerClientException) {
        return true;
      }
      if (cause.getCause() == cause) break;
    }
    return false;
  }

  /**
   * The failure a non-zero exit becomes. Typed rather than a bare {@code RuntimeException}, which
   * no advice matched and the HTTP catch-all therefore answered as a 500 defect — see
   * {@link ContainerCommandFailedException}.
   */
  static ContainerCommandFailedException commandFailure(
      String operation, int exitCode, boolean sensitive, String stdout, String stderr) {
    if (sensitive) {
      return new ContainerCommandFailedException(
          operation + " failed with exit code " + exitCode);
    }
    String detail = stderr.trim().isEmpty() ? stdout.trim() : stderr.trim();
    if (detail.isEmpty()) detail = "exit code " + exitCode;
    if (detail.length() > 500) detail = detail.substring(0, 500);
    return new ContainerCommandFailedException(operation + " failed: " + detail);
  }
}
