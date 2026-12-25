package missioncontrol.framework.claudecode;

import static missioncontrol.framework.claudecode.LocalContainer.HOST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.BooleanSupplier;
import missioncontrol.agents.api.RunDto;
import missioncontrol.agents.api.RunDto.Status;
import missioncontrol.agents.api.RunRequest;
import missioncontrol.agents.api.RunSettingsDto;
import missioncontrol.framework.AgentRuns;
import missioncontrol.framework.LogLineDto;
import missioncontrol.framework.ResourceConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code runs.js}, really run: its supervisors, the processes it kills, the image's launcher. */
class ClaudeCodeRunsTest {

  private static final String RUNS = "/data/profiles/ops/.mission-control/runs/";

  @TempDir
  Path root;

  private LocalContainer container;
  private ClaudeCodeRuns runs;
  private final List<String> started = new ArrayList<>();

  @BeforeEach
  void anAgent() throws IOException {
    container = new LocalContainer(root);
    ClaudeCodeContainer files = new ClaudeCodeContainer(container);
    runs = new ClaudeCodeRuns(files, new ClaudeCodeSettings(files));
    container.write("/data/profiles/ops/settings.json", "{}");
    Files.createDirectories(container.file("/data/workspace"));
  }

  @AfterEach
  void nothingRunsOn() {
    started.forEach(id -> runs.cancel(HOST, "c1", "ops", id));
    started.forEach(this::end);
  }

  private static RunRequest prompt(String prompt) {
    return new RunRequest(prompt, null, null, null, null, null, null);
  }

  private RunDto start(RunRequest request) {
    RunDto run = runs.start(HOST, "c1", "ops", AgentRuns.newRunId(), request);
    started.add(run.runId());
    return run;
  }

  private RunDto get(String id) {
    return runs.get(HOST, "c1", "ops", id);
  }

  private RunDto end(String id) {
    await(() -> get(id).status().ended());
    return get(id);
  }

  private static void await(BooleanSupplier condition) {
    long deadline = System.nanoTime() + 30_000_000_000L;
    while (!condition.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, "waited 30 seconds for nothing");
      try {
        Thread.sleep(100);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private long pid(String file) {
    try {
      return Long.parseLong(container.read(file).trim());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static boolean alive(long pid) {
    return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
  }

  /** The argv of the last headless {@code claude}. */
  private List<String> called() throws IOException {
    return container.claude().stream().filter(argv -> argv.contains("-p")).toList().getLast();
  }

  // ── what a run answers ─────────────────────────────────────────────────────

  @Test
  void aRunIsAnsweredAtOnceAndReadLater() throws Exception {
    RunDto queued = start(new RunRequest("fake:sleep 1\nfake:deny Bash\nsay hello", "opus", "max",
        "plan", List.of("Bash(git log *)", "Read"), List.of("WebFetch"), 60));
    assertEquals(Status.queued, queued.status());
    assertNull(queued.result());

    // by an instance that knows nothing of it, as after a restart of the server
    runs = new ClaudeCodeRuns(new ClaudeCodeContainer(container),
        new ClaudeCodeSettings(new ClaudeCodeContainer(container)));
    RunDto run = end(queued.runId());

    assertEquals(Status.ok, run.status(), String.valueOf(run.error()));
    assertEquals("done in workspace: say hello", run.result());
    assertEquals(0, run.exitCode());
    assertEquals(3, run.turns());
    assertNotNull(run.sessionId());
    assertEquals(List.of(new RunDto.Denial("Bash", "{\"command\":\"curl example.com\"}")), run.denials());
    assertTrue(run.startedAt() >= run.createdAt() && run.endedAt() >= run.startedAt() + 1000);
    assertEquals(List.of("-p", "--output-format", "json", "--permission-mode", "plan", "--model",
        "opus", "--effort", "max", "--allowedTools", "Bash(git log *)", "Read", "--disallowedTools",
        "WebFetch"), called());

    RunDto listed = runs.list(HOST, "c1", "ops", 10).getFirst();
    assertNull(listed.result(), "a listing of long answers would be cut");
    assertEquals(List.of(new RunDto.Denial("Bash", null)), listed.denials());
  }

  @Test
  void aRunThatFailsSaysWhy() {
    RunDto refused = end(start(prompt("fake:error Not logged in · Please run /login")).runId());
    assertEquals(Status.error, refused.status());
    assertEquals("Not logged in · Please run /login", refused.error());
    assertEquals(1, refused.exitCode());

    RunDto garbage = end(start(prompt("fake:garbage")).runId());
    assertEquals(Status.error, garbage.status());
    assertEquals("the agent did not answer in JSON: Segmentation fault", garbage.error());
    assertNull(garbage.turns());
  }

  @Test
  void onlyTheAgentsUserReadsWhatWasAsked() throws Exception {
    RunDto run = end(start(prompt("a private matter")).runId());

    for (String name : List.of("run.json", "prompt", "stdout")) {
      assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
          Files.getPosixFilePermissions(container.file(RUNS + run.runId() + "/" + name))), name);
    }
    assertFalse(container.claude().toString().contains("private matter"), "in a process list");
  }

  // ── one at a time ──────────────────────────────────────────────────────────

  @Test
  void runsOfAnAgentTakeTurnsInTheOrderTheyCame() throws Exception {
    String order = container.file("/data/order").toString();
    RunDto first = start(prompt("fake:sleep 2\nfake:write " + order + " first"));
    RunDto second = start(prompt("fake:write " + order + " second"));
    await(() -> get(first.runId()).status() == Status.running);
    assertEquals(Status.queued, get(second.runId()).status());

    RunDto last = end(second.runId());

    assertEquals("first\nsecond\n", container.read("/data/order"));
    assertTrue(last.startedAt() >= get(first.runId()).endedAt());
  }

  @Test
  void theSameIdIsLaunchedOnce() throws Exception {
    String id = AgentRuns.newRunId();
    runs.start(HOST, "c1", "ops", id, prompt("once"));
    end(id);

    assertEquals(Status.ok, runs.start(HOST, "c1", "ops", id, prompt("once")).status());

    assertEquals(1, runs.list(HOST, "c1", "ops", 10).size());
    assertEquals(1, container.claude().size());
  }

  private void known(int age, String status) throws IOException {
    String id = "old-" + age;
    container.write(RUNS + id + "/run.json", """
        {"runId":"%s","status":"%s","createdAt":%d,"timeoutSeconds":1,"prompt":"","permissionMode":"plan",
         "allowedTools":[],"disallowedTools":[],"resultTruncated":false,"denials":[]}"""
        .formatted(id, status, System.currentTimeMillis() - age));
  }

  @Test
  void theOldestGoAndTheQueueEnds() throws Exception {
    for (int age = 1; age <= 200; age++) known(age * 1000, "ok");
    end(start(prompt("one more")).runId());

    assertEquals(200, runs.list(HOST, "c1", "ops", 1000).size());
    assertThrows(NoSuchElementException.class, () -> get("old-200000"));
    assertEquals(Status.ok, get("old-199000").status());

    for (int age = 1; age <= 20; age++) known(age, "queued");
    assertThrows(ResourceConflictException.class, () -> start(prompt("too many")));
  }

  @Test
  void aRunCountsAsWorkInTheContainer() throws IOException {
    ClaudeCodeContainer files = new ClaudeCodeContainer(container);
    ClaudeCodeSettings settings = new ClaudeCodeSettings(files);
    ClaudeCodeProfiles profiles = new ClaudeCodeProfiles(files, settings, new ClaudeCodeSessions(files),
        new ClaudeCodeLogin(files), runs);
    container.write("/data/.fake/agents", "[]");
    assertEquals(0, profiles.activity(HOST, "c1").activeAgents());

    start(prompt("fake:sleep 60"));
    assertEquals(List.of("ops"), profiles.activity(HOST, "c1").busyProfiles());
  }

  // ── the end of a run ───────────────────────────────────────────────────────

  @Test
  void aTimeoutStopsTheWholeTree() {
    RunDto run = end(start(new RunRequest("fake:child", null, null, null, null, null, 1)).runId());

    assertEquals(Status.timed_out, run.status());
    assertEquals("stopped after 1 seconds", run.error());
    assertEquals(143, run.exitCode());
    assertFalse(alive(pid("/data/.fake/child")), "what it started is still running");
  }

  @Test
  void oneThatWillNotStopIsKilledWithItsChildren() {
    RunDto run = start(prompt("fake:stubborn\nfake:child"));
    await(() -> Files.exists(container.file("/data/.fake/child")));

    assertEquals(Status.running, runs.cancel(HOST, "c1", "ops", run.runId()).status());
    // its child obeyed, and with it the prompt is through; so it is given something else to wait for
    assertEquals(Status.cancelled, end(run.runId()).status());
    assertFalse(alive(pid("/data/.fake/child")));

    RunDto deaf = start(prompt("fake:stubborn\nfake:sleep 60"));
    await(() -> get(deaf.runId()).status() == Status.running);
    runs.cancel(HOST, "c1", "ops", deaf.runId());
    RunDto ended = end(deaf.runId());
    assertEquals(Status.cancelled, ended.status());
    assertEquals(137, ended.exitCode());
  }

  @Test
  void aRunThatWaitsIsCancelledWithoutEverStarting() throws Exception {
    RunDto first = start(prompt("fake:sleep 60"));
    RunDto second = start(prompt("never"));
    runs.cancel(HOST, "c1", "ops", second.runId());

    RunDto cancelled = end(second.runId());
    assertEquals(Status.cancelled, cancelled.status());
    assertNull(cancelled.startedAt());
    runs.cancel(HOST, "c1", "ops", first.runId());
    assertEquals(Status.cancelled, end(first.runId()).status());
    assertEquals(1, container.claude().size());

    // an end is an end
    assertEquals(Status.cancelled, runs.cancel(HOST, "c1", "ops", first.runId()).status());
  }

  @Test
  void aRunWhoseContainerWentAwayIsInterruptedAndHoldsUpNobody() throws Exception {
    RunDto run = start(prompt("fake:sleep 5"));
    await(() -> get(run.runId()).status() == Status.running);
    // the pid now belongs to somebody else, as it may after a restart
    container.write(RUNS + run.runId() + "/supervisor", String.valueOf(ProcessHandle.current().pid()));

    RunDto interrupted = get(run.runId());
    assertEquals(Status.error, interrupted.status());
    assertTrue(interrupted.error().startsWith("interrupted"), interrupted.error());
    assertNull(interrupted.endedAt());

    assertEquals(Status.ok, end(start(prompt("next")).runId()).status());
  }

  // ── what is refused ────────────────────────────────────────────────────────

  @Test
  void whatIsNotAnOptionNeverReachesTheCommandLine() throws Exception {
    List<RunRequest> refused = List.of(
        new RunRequest("x", "--dangerously-skip-permissions", null, null, null, null, null),
        new RunRequest("x", null, "extreme", null, null, null, null),
        new RunRequest("x", null, null, "bypassPermissions", null, null, null),
        new RunRequest("x", null, null, null, List.of("--dangerously-skip-permissions"), null, null),
        new RunRequest("x", null, null, null, List.of("Read,Bash(*)"), null, null),
        new RunRequest("x", null, null, null, null, List.of("Bash(rm\n*)"), null));
    for (RunRequest request : refused) {
      assertThrows(IllegalArgumentException.class, () -> start(request), request.toString());
    }
    assertThrows(IllegalArgumentException.class, () -> get("../../default"));
    assertThrows(IllegalArgumentException.class, () -> runs.list(HOST, "c1", "../ops", 1));
    assertThrows(NoSuchElementException.class, () -> runs.list(HOST, "c1", "nobody", 1));
    assertThrows(NoSuchElementException.class, () -> get(AgentRuns.newRunId()));
    assertTrue(container.claude().isEmpty());
  }

  @Test
  void onlyWhatAddsToTheSavedSettingsWidensThem() {
    RunSettingsDto none = new RunSettingsDto(null, null, List.of(), List.of());
    assertFalse(runs.widens(prompt("x"), none));
    assertFalse(runs.widens(new RunRequest("x", null, "max", "dontAsk", List.of(), List.of("Bash"), null), none));
    assertTrue(runs.widens(new RunRequest("x", null, null, null, List.of("Bash"), null, null), none));
    assertTrue(runs.widens(mode("acceptEdits"), none));
    assertTrue(runs.widens(mode("auto"), none));
  }

  @Test
  void leavingASavedPlanModeWidensWhateverTheOtherModeIs() {
    RunSettingsDto plan = new RunSettingsDto(null, "plan", List.of("Write"), List.of());
    assertFalse(runs.widens(prompt("x"), plan));
    assertFalse(runs.widens(mode("plan"), plan));
    assertTrue(runs.widens(mode("dontAsk"), plan));
    assertTrue(runs.widens(mode("default"), plan));
  }

  private static RunRequest mode(String permissionMode) {
    return new RunRequest("x", null, null, permissionMode, null, null, null);
  }

  // ── settings ───────────────────────────────────────────────────────────────

  @Test
  void savedSettingsAreWhatARunUsesAndNothingElseIsTouched() throws Exception {
    container.write("/data/profiles/ops/settings.json", """
        {"model":"opus","env":{"A":"b"},"permissions":{"ask":["Bash(rm *)"],"allow":["Read"]}}""");

    RunSettingsDto saved = runs.saveSettings(HOST, "c1", "ops",
        new RunSettingsDto("high", "acceptEdits", null, List.of("WebFetch")));

    assertEquals(new RunSettingsDto("high", "acceptEdits", List.of("Read"), List.of("WebFetch")), saved);
    assertEquals(ClaudeCodeSettings.JSON.readTree("""
        {"model":"opus","env":{"A":"b"},"effortLevel":"high","permissions":{"ask":["Bash(rm *)"],
         "allow":["Read"],"deny":["WebFetch"],"defaultMode":"acceptEdits"}}"""),
        ClaudeCodeSettings.JSON.readTree(container.read("/data/profiles/ops/settings.json")));

    end(start(prompt("x")).runId());
    assertEquals(List.of("-p", "--output-format", "json", "--permission-mode", "acceptEdits",
        "--effort", "high"), called());
    end(start(new RunRequest("x", null, "low", "plan", null, null, null)).runId());
    assertEquals(List.of("-p", "--output-format", "json", "--permission-mode", "plan",
        "--effort", "low"), called());

    runs.saveSettings(HOST, "c1", "ops", new RunSettingsDto("", "", List.of(), List.of()));
    assertEquals(ClaudeCodeSettings.JSON.readTree("""
        {"model":"opus","env":{"A":"b"},"permissions":{"ask":["Bash(rm *)"]}}"""),
        ClaudeCodeSettings.JSON.readTree(container.read("/data/profiles/ops/settings.json")));
  }

  @Test
  void settingsARunCouldNotUseAreRefused() {
    for (RunSettingsDto wrong : List.of(new RunSettingsDto("max", null, null, null),
        new RunSettingsDto(null, "bypassPermissions", null, null),
        new RunSettingsDto(null, null, List.of("not a rule"), null),
        new RunSettingsDto(null, null, null, List.of("--x")))) {
      assertThrows(IllegalArgumentException.class,
          () -> runs.saveSettings(HOST, "c1", "ops", wrong), wrong.toString());
    }
    assertThrows(NoSuchElementException.class, () -> runs.saveSettings(HOST, "c1", "nobody",
        new RunSettingsDto("low", null, null, null)));
  }

  @Test
  void aModeThatAsksNobodyIsNotTakenOverFromASession() throws Exception {
    container.write("/data/profiles/ops/settings.json",
        "{\"permissions\":{\"defaultMode\":\"bypassPermissions\"}}");

    assertNull(runs.settings(HOST, "c1", "ops").permissionMode());
    end(start(prompt("x")).runId());
    assertEquals(List.of("-p", "--output-format", "json", "--permission-mode", "dontAsk"), called());
  }

  // ── logs ───────────────────────────────────────────────────────────────────

  @Test
  void theLogTellsEveryRunFromItsStartToItsEnd() {
    assertEquals(List.of(), runs.logs(HOST, "c1", "ops", 100));

    String first = end(start(prompt("fake:deny Bash\nsay hello")).runId()).runId();
    String second = end(start(prompt("fake:error it broke")).runId()).runId();

    List<LogLineDto> lines = runs.logs(HOST, "c1", "ops", 100);
    assertEquals(List.of(
        first + " started, dontAsk: fake:deny Bash say hello",
        first + " was not allowed to use Bash: {\"command\":\"curl example.com\"}",
        first + " ok after 0 s: done in workspace: say hello",
        second + " started, dontAsk: fake:error it broke",
        second + " error after 0 s: it broke"),
        lines.stream().map(line -> line.msg().replaceAll("after \\d+ s", "after 0 s")).toList());
    assertEquals(List.of("info", "warn", "info", "info", "error"),
        lines.stream().map(LogLineDto::level).toList());
    assertEquals(lines.subList(3, 5), runs.logs(HOST, "c1", "ops", 2));
  }
}
