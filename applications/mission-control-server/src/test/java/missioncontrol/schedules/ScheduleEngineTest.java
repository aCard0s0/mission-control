package missioncontrol.schedules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.exception.NotFoundException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.stream.Stream;
import missioncontrol.agents.RoutedFiles;
import missioncontrol.agents.RoutedRuns;
import missioncontrol.agents.api.FileListingDto;
import missioncontrol.agents.api.CreateCronJobRequest;
import missioncontrol.agents.api.CronJobDto;
import missioncontrol.agents.api.RunDto.Status;
import missioncontrol.agents.api.UpdateCronJobRequest;
import missioncontrol.audit.AuditLog;
import missioncontrol.audit.McpExecSwitch;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.LogLineDto;
import missioncontrol.framework.ResourceConflictException;
import missioncontrol.framework.UpstreamUnavailableException;
import missioncontrol.hosts.HostService;
import missioncontrol.schedules.Schedule.State;
import missioncontrol.support.FakeRuns;
import missioncontrol.support.SqliteTestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Time is the test's, SQLite is real, and an agent's run ends when the test says so. */
class ScheduleEngineTest {

  private static final DockerHostRef HOST = new DockerHostRef("dh", "unix:///sock");
  private static final Instant START = Instant.parse("2026-03-01T10:07:00Z");

  private final FakeRuns runs = new FakeRuns("researcher", "validator", "deployer");
  private final RoutedRuns routed = mock(RoutedRuns.class);
  private final RoutedFiles files = mock(RoutedFiles.class);
  private final HostService hosts = mock(HostService.class);
  private SqliteTestDatabase database;
  private AuditLog audit;
  private Instant now = START;
  private ScheduleEngine engine;

  private final Clock clock = new Clock() {
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return now; }
  };

  @BeforeEach
  void aServer() throws Exception {
    database = SqliteTestDatabase.open();
    audit = new AuditLog(database.jdbc());
    when(hosts.ref("dh")).thenReturn(HOST);
    when(hosts.requireConnected("dh")).thenReturn(HOST);
    when(routed.of(eq(HOST), any())).thenReturn(runs);
    restart();
  }

  @AfterEach
  void close() throws Exception {
    database.close();
  }

  /** What a new process knows: the database, and nothing else. */
  private void restart() {
    engine = new ScheduleEngine(new ScheduleRepository(database.jdbc(), new ObjectMapper()), routed,
        files, hosts, audit, new McpExecSwitch(false), clock, Runnable::run);
  }

  private void pass(Duration time) {
    now = now.plus(time);
    engine.tick();
  }

  /** Half an hour, in the steps a running server takes it in. */
  private void passHalfAnHour() {
    for (int i = 0; i < 30; i++) pass(Duration.ofMinutes(1));
  }

  private static ScheduleStep step(String agent) {
    return new ScheduleStep(agent, "work as " + agent, null, null, null, null, null, null, null);
  }

  private static ScheduleStep stepWhen(String agent, String files) {
    return new ScheduleStep(agent, "work", null, null, null, null, null, null, new ScheduleStep.When(files));
  }

  private String create(Integer repeat, String until, ScheduleStep finalStep, ScheduleStep... steps) {
    return engine.create(new CreateScheduleRequest(
        "dh", "c1", "desk", "every 30m", repeat, until, List.of(steps), finalStep)).id();
  }

  private void end(String agent, Status status) {
    runs.end(agent, status);
    engine.tick();
  }

  private List<String> events(String id) {
    return engine.get(id).events().stream().map(ScheduleDto.Event::msg).toList();
  }

  // ── a schedule from its start to its end ───────────────────────────────────

  @Test
  void agentsRunOneAfterTheOtherUntilTheRepeatsAreUsedUpAndThenTheFinalStep() {
    String id = create(2, null, step("deployer"), step("researcher"), step("validator"));
    assertEquals(START.plus(Duration.ofMinutes(30)).toEpochMilli(), engine.get(id).nextRunAt());
    pass(Duration.ofMinutes(29));
    assertTrue(runs.launched.isEmpty(), "not due yet");

    pass(Duration.ofMinutes(1));
    assertEquals(List.of("c1/researcher"), runs.launched);
    assertEquals("researcher", engine.get(id).current().agent());
    end("researcher", Status.ok);
    assertEquals(List.of("c1/researcher", "c1/validator"), runs.launched);
    end("validator", Status.ok);
    assertEquals(1, engine.get(id).done());
    assertNull(engine.get(id).current());

    passHalfAnHour();
    assertNull(engine.get(id).nextRunAt(), "that was the last one");
    end("researcher", Status.ok);
    end("validator", Status.ok);
    assertTrue(runs.running("deployer"));
    end("deployer", Status.ok);

    ScheduleDto over = engine.get(id);
    assertEquals(State.ended, over.state());
    assertEquals("repeat", over.endReason());
    assertEquals(List.of(2, 2, 0, 0), List.of(over.started(), over.done(), over.failed(), over.skipped()));
    assertEquals("result of validator", over.steps().get(1).last().result());
    assertEquals("ok", over.finalStep().last().status());
    passHalfAnHour();
    assertEquals(5, runs.launched.size(), "nothing after the end");
  }

  @Test
  void whateverIsReachedFirstEndsIt() {
    String id = create(48, "2026-03-01T11:07:00Z", null, step("researcher"));
    passHalfAnHour();
    end("researcher", Status.ok);

    assertEquals(State.ended, engine.get(id).state(), "the next would be due when it is over");
    assertEquals("until", engine.get(id).endReason());
    assertEquals(1, runs.launched.size());
  }

  @Test
  void aCycleStillRunningSkipsTheNextOneWhichIsCountedAndUsesUpNoRepeat() {
    String id = create(2, null, null, step("researcher"));
    passHalfAnHour();
    passHalfAnHour();

    assertEquals(1, runs.launched.size());
    assertEquals(1, engine.get(id).skipped());
    assertEquals("skipped a due time: the cycle before is still running", events(id).getFirst());

    end("researcher", Status.ok);
    passHalfAnHour();
    assertEquals(2, runs.launched.size());
    assertEquals(2, engine.get(id).started());
  }

  @Test
  void aFailureDropsTheRestOfItsCycleAndTheNextStartsAfresh() {
    String id = create(null, null, null, step("researcher"), step("validator"));
    for (Status failure : List.of(Status.error, Status.timed_out, Status.cancelled)) {
      passHalfAnHour();
      end("researcher", failure);
      assertEquals(failure.name(), engine.get(id).steps().getFirst().last().status());
      assertNull(engine.get(id).current());
    }
    assertEquals(3, engine.get(id).failed());
    assertEquals(List.of("c1/researcher", "c1/researcher", "c1/researcher"), runs.launched);
  }

  @Test
  void aStepWithNothingToDoIsPassedOver() {
    when(files.list(HOST, "c1", "board/open")).thenThrow(new NoSuchElementException("no folder"));
    String id = create(null, null, null, stepWhen("researcher", "board/open/*.md"), step("validator"));
    passHalfAnHour();
    assertEquals("not_needed", engine.get(id).steps().getFirst().last().status());
    assertEquals(List.of("c1/validator"), runs.launched);
    end("validator", Status.ok);
    assertEquals(1, engine.get(id).done());

    org.mockito.Mockito.doReturn(new FileListingDto("board/open", List.of(
        entry("notes.txt", "file"), entry("old.md", "dir")), false)).when(files).list(HOST, "c1", "board/open");
    passHalfAnHour();
    assertEquals(2, runs.launched.size(), "neither is a file that matches");
    end("validator", Status.ok);

    org.mockito.Mockito.doReturn(new FileListingDto("board/open", List.of(entry("a.md", "file")), false))
        .when(files).list(HOST, "c1", "board/open");
    passHalfAnHour();
    assertTrue(runs.running("researcher"));
  }

  @Test
  void aConditionMayBeInTheSharedFolderItselfAndALongListingCounts() {
    when(files.list(HOST, "c1", "")).thenReturn(new FileListingDto("", List.of(), true));
    create(null, null, null, stepWhen("researcher", "go"));
    passHalfAnHour();
    assertTrue(runs.running("researcher"), "the file may be among those not listed");
  }

  @Test
  void askingTwiceChangesNothingAndAListingCanBeNarrowed() {
    String id = create(null, null, null, step("researcher"));
    Long next = engine.get(id).nextRunAt();
    assertEquals(next, engine.resume(id).nextRunAt());
    engine.pause(id);
    int events = events(id).size();
    assertEquals(State.paused, engine.pause(id).state());
    assertEquals(events, events(id).size());

    assertEquals(1, engine.list("dh", "c1").size());
    assertEquals(0, engine.list("elsewhere", null).size());
    assertEquals(0, engine.list("dh", "c2").size());
  }

  private static FileListingDto.Entry entry(String name, String type) {
    return new FileListingDto.Entry(name, type, 1, "0644", 1);
  }

  // ── what an operator does to it ────────────────────────────────────────────

  @Test
  void aPausedScheduleFinishesItsCycleAndStartsNoOther() {
    String id = create(null, null, null, step("researcher"), step("validator"));
    passHalfAnHour();
    assertNull(engine.pause(id).nextRunAt());
    end("researcher", Status.ok);
    end("validator", Status.ok);
    passHalfAnHour();
    passHalfAnHour();
    assertEquals(2, runs.launched.size());

    pass(Duration.ofMinutes(5));
    assertEquals(START.plus(Duration.ofMinutes(120)).toEpochMilli(), engine.resume(id).nextRunAt());
    assertEquals(0, engine.get(id).skipped(), "what passed while paused was not missed");
    passHalfAnHour();
    assertEquals(3, runs.launched.size());
  }

  @Test
  void anExtraCycleIsNotOneOfTheRepeats() {
    String id = create(1, null, null, step("researcher"));
    engine.run(id);
    assertTrue(runs.running("researcher"));
    assertThrows(ResourceConflictException.class, () -> engine.run(id));
    assertThrows(ResourceConflictException.class, () -> engine.delete(id));
    end("researcher", Status.ok);
    assertEquals(State.active, engine.get(id).state());
    assertEquals(0, engine.get(id).started());

    passHalfAnHour();
    end("researcher", Status.ok);
    assertEquals(State.ended, engine.get(id).state());
    assertThrows(ResourceConflictException.class, () -> engine.run(id));
  }

  @Test
  void stoppingLetsTheRunningStepFinishDropsTheOthersAndRunsTheFinalOne() {
    String id = create(null, null, step("deployer"), step("researcher"), step("validator"));
    passHalfAnHour();

    assertEquals(State.stopping, engine.stop(id, false).state());
    assertTrue(runs.running("researcher"));
    assertThrows(ResourceConflictException.class, () -> engine.resume(id));
    end("researcher", Status.ok);
    assertEquals(List.of("c1/researcher", "c1/deployer"), runs.launched);
    end("deployer", Status.ok);

    assertEquals("stopped", engine.get(id).endReason());
    assertEquals(0, engine.get(id).failed());
  }

  @Test
  void stoppingDropsAStepOnlyWhenTheContainerDoesNotKnowItsRun() {
    String unheard = create(null, null, step("deployer"), step("researcher"));
    runs.lost = new UpstreamUnavailableException("timed out");   // launched, but nobody heard
    passHalfAnHour();
    engine.stop(unheard, false);
    assertEquals(List.of("c1/researcher"), runs.launched, "it is waited for before the final step");
    assertNotNull(engine.get(unheard).current());
    end("researcher", Status.ok);
    assertEquals(List.of("c1/researcher", "c1/deployer"), runs.launched);
    end("deployer", Status.ok);
    assertEquals("ok", engine.get(unheard).steps().getFirst().last().status());

    String never = create(null, null, null, step("validator"));
    runs.down = new UpstreamUnavailableException("the daemon is down");
    passHalfAnHour();
    engine.stop(never, false);
    assertEquals(State.stopping, engine.get(never).state(), "nobody can tell yet");
    runs.down = null;
    pass(Duration.ofSeconds(5));
    assertEquals(State.ended, engine.get(never).state());
    assertEquals(2, runs.launched.size());
    assertTrue(events(never).contains("not started: the schedule is being stopped"));
  }

  @Test
  void stoppingNowCancelsTheRunningStepAndThenTheFinalOne() {
    String id = create(null, null, step("deployer"), step("researcher"));
    passHalfAnHour();
    engine.stop(id, true);
    assertEquals("cancelled", engine.get(id).steps().getFirst().last().status());
    assertTrue(runs.running("deployer"));

    engine.stop(id, true);
    assertEquals(State.ended, engine.get(id).state());
    assertEquals(0, engine.get(id).failed());
  }

  @Test
  void stoppingAnIdleScheduleEndsItAtOnceAndOnlyThenIsThereNothingInTheWayOfDeletingIt() {
    String id = create(null, null, null, step("researcher"));
    assertEquals(List.of("desk"), engine.using("c1", "researcher"));
    assertEquals(State.ended, engine.stop(id, false).state());
    assertEquals(List.of(), engine.using("c1", "researcher"));

    engine.delete(id);
    assertThrows(NoSuchElementException.class, () -> engine.get(id));
    assertEquals(0, database.jdbc().queryForObject("SELECT COUNT(*) FROM schedule_events", Integer.class));
  }

  // ── restarts, of the server and of the container ───────────────────────────

  @Test
  void aRestartInTheMiddleOfAStepStartsNothingTwiceAndCarriesOn() {
    String id = create(null, null, null, step("researcher"), step("validator"));
    passHalfAnHour();

    restart();
    pass(Duration.ofSeconds(5));
    assertEquals(1, runs.launched.size());
    runs.end("researcher", Status.ok);   // while nobody was looking
    restart();
    pass(Duration.ofSeconds(5));

    assertEquals(List.of("c1/researcher", "c1/validator"), runs.launched);
    assertEquals("ok", engine.get(id).steps().getFirst().last().status());
  }

  /** One cycle of two steps with a final one, and Mission Control about to go while the first runs. */
  private String theFirstOfTwoStepsIsRunning() {
    String id = create(1, null, step("deployer"), step("researcher"), step("validator"));
    passHalfAnHour();
    assertEquals(List.of("c1/researcher"), runs.launched);
    return id;
  }

  private void theRestRunsOnceAndInOrder(String id) {
    assertEquals(List.of("c1/researcher", "c1/validator"), runs.launched);
    end("validator", Status.ok);
    assertEquals(List.of("c1/researcher", "c1/validator", "c1/deployer"), runs.launched);
    end("deployer", Status.ok);
    passHalfAnHour();
    passHalfAnHour();
    assertEquals(3, runs.launched.size());
    assertEquals(State.ended, engine.get(id).state());
    assertEquals("repeat", engine.get(id).endReason());
    assertEquals(1, engine.get(id).done());
  }

  @Test
  void aStepThatEndsWhileTheServerIsDownIsFollowedByTheNextOnce() {
    String id = theFirstOfTwoStepsIsRunning();

    runs.end("researcher", Status.ok);
    now = now.plus(Duration.ofMinutes(45));
    restart();
    engine.tick();

    theRestRunsOnceAndInOrder(id);
  }

  @Test
  void aStepThatEndsAfterTheServerIsBackIsFollowedByTheNextOnce() {
    String id = theFirstOfTwoStepsIsRunning();

    now = now.plus(Duration.ofMinutes(45));
    restart();
    engine.tick();
    pass(Duration.ofSeconds(5));
    assertEquals(List.of("c1/researcher"), runs.launched, "still running, and not started again");
    end("researcher", Status.ok);

    theRestRunsOnceAndInOrder(id);
  }

  @Test
  void aRestartBetweenTheSaveAndTheLaunchLaunchesOnce() {
    String id = create(null, null, null, step("researcher"));
    runs.down = new UpstreamUnavailableException("the daemon is down");
    passHalfAnHour();
    assertNotNull(engine.get(id).current().runId(), "saved, so that it can be found again");
    assertTrue(runs.launched.isEmpty());

    runs.down = null;
    runs.lost = new UpstreamUnavailableException("timed out");   // launched, but nobody heard
    restart();
    pass(Duration.ofSeconds(5));
    pass(Duration.ofSeconds(5));

    assertEquals(1, runs.launched.size());
    end("researcher", Status.ok);
    assertEquals(1, engine.get(id).done());
  }

  @Test
  void dueTimesMissedWhileTheServerWasDownAreCountedAndNotMadeUpFor() {
    String id = create(null, null, null, step("researcher"));
    now = now.plus(Duration.ofMinutes(100));
    restart();
    engine.tick();

    assertTrue(runs.launched.isEmpty());
    assertEquals(3, engine.get(id).skipped());
    assertEquals(START.plus(Duration.ofMinutes(120)).toEpochMilli(), engine.get(id).nextRunAt());
    assertEquals("missed 3 due times: Mission Control was not running", events(id).getFirst());
  }

  @Test
  void aScheduleWhoseEndPassedWhileTheServerWasDownStillRunsItsFinalStep() {
    String id = create(null, "2026-03-01T11:00:00Z", step("deployer"), step("researcher"));
    now = now.plus(Duration.ofHours(5));
    restart();
    engine.tick();
    assertEquals(List.of("c1/deployer"), runs.launched);
    end("deployer", Status.ok);
    assertEquals("until", engine.get(id).endReason());
  }

  @Test
  void aReplacedContainerKeepsItsSchedule() {
    String id = create(null, null, null, step("researcher"));
    assertEquals(1, new ScheduleRepository(database.jdbc(), new ObjectMapper())
        .onContainerReplaced("dh", "c1", "c2"));
    passHalfAnHour();
    assertEquals(List.of("c2/researcher"), runs.launched);
    assertEquals("c2", engine.get(id).containerId());
  }

  @Test
  void aContainerThatDoesNotAnswerIsWaitedForAndThenTheCycleFails() {
    String id = create(null, null, null, step("researcher"));
    passHalfAnHour();
    runs.down = new UpstreamUnavailableException("restarting");
    pass(Duration.ofMinutes(1));
    pass(Duration.ofMinutes(8));
    assertNotNull(engine.get(id).current(), "a restart takes a moment");
    runs.down = null;
    pass(Duration.ofSeconds(5));
    assertTrue(runs.running("researcher"));

    runs.down = new UpstreamUnavailableException("gone for good");
    pass(Duration.ofMinutes(1));
    pass(Duration.ofMinutes(10));
    assertNull(engine.get(id).current());
    assertEquals(1, engine.get(id).failed());
    assertEquals(State.active, engine.get(id).state());
  }

  @Test
  void aContainerThatIsGoneEndsTheSchedule() {
    String id = create(null, null, step("deployer"), step("researcher"));
    runs.down = new NotFoundException("no such container");
    passHalfAnHour();
    pass(Duration.ofMinutes(10));
    assertEquals(State.ended, engine.get(id).state());
    assertEquals("container_gone", engine.get(id).endReason());
  }

  @Test
  void aStepTheContainerRefusesFailsAtOnceAndNotAfterTenMinutes() {
    String id = create(null, null, null, step("researcher"), step("validator"));
    runs.down = new ResourceConflictException("20 runs are waiting");
    passHalfAnHour();

    assertNull(engine.get(id).current());
    assertEquals(1, engine.get(id).failed());
    assertEquals("20 runs are waiting", engine.get(id).steps().getFirst().last().error());
    assertTrue(events(id).getFirst().startsWith("error: 20 runs are waiting"), events(id).getFirst());
  }

  // ── what is refused, and what is on record ─────────────────────────────────

  @Test
  void whatCouldNotRunIsRefusedWhileSomebodyIsThereToReadIt() {
    assertThrows(NoSuchElementException.class, () -> create(1, null, null, step("nobody")));
    assertThrows(NoSuchElementException.class, () -> create(1, null, step("nobody"), step("researcher")));
    assertThrows(IllegalArgumentException.class, () -> create(1, null, null, new ScheduleStep(
        "researcher", "x", null, null, "bypassPermissions", null, null, null, null)));
    assertThrows(IllegalArgumentException.class,
        () -> create(1, null, null, stepWhen("researcher", "board/*/open.md")));
    for (String until : List.of("2026-03-01T10:20:00Z", "2020-01-01T00:00:00Z", "2026-12-01T10:00:00", "soon")) {
      assertThrows(IllegalArgumentException.class, () -> create(1, until, null, step("researcher")), until);
    }
    doAnswer(call -> { throw new IllegalArgumentException("the whole id"); })
        .when(routed).requireFullId(HOST, "c1");
    assertThrows(IllegalArgumentException.class, () -> create(1, null, null, step("researcher")));
    assertTrue(engine.list(null, null).isEmpty());
  }

  @Test
  void aTimingIsAnIntervalOrFiveFieldsOfCron() {
    long at = START.toEpochMilli();
    assertEquals(Instant.parse("2026-03-01T10:30:00Z").toEpochMilli(),
        Timing.parse("*/30 * * * *").next(at, at, ZoneOffset.UTC));
    assertEquals(Instant.parse("2026-03-01T12:07:00Z").toEpochMilli(),
        Timing.parse("every 2h").next(at, at, ZoneOffset.UTC));
    assertEquals(Instant.parse("2026-03-01T14:07:00Z").toEpochMilli(), Timing.parse("every 2h")
        .next(at, Instant.parse("2026-03-01T12:07:00Z").toEpochMilli(), ZoneOffset.UTC));
    for (String wrong : List.of("every 0m", "every 30s", "every", "30m", "* * * *", "0 * * * * *",
        "99 * * * *", "@daily", "")) {
      assertThrows(IllegalArgumentException.class, () -> Timing.parse(wrong), wrong);
    }
  }

  @Test
  void eachRunIsAuditedAndTheAgentsLogTellsOfIt() {
    String id = create(null, null, null, step("researcher"), step("validator"));
    passHalfAnHour();
    end("researcher", Status.error);

    AuditLog.Entry entry = audit.recent(1).getFirst();
    assertEquals("schedule", entry.via());
    assertEquals("dh/c1/researcher", entry.target());
    assertEquals("schedule " + id, entry.route());
    assertFalse(entry.toString().contains("work as"), "no prompt on record");

    List<LogLineDto> log = engine.log("c1", "researcher", 100);
    assertEquals(List.of("desk: created: every 30m", "desk: cycle 1 started"),
        log.subList(0, 2).stream().map(LogLineDto::msg).toList());
    assertEquals("error", log.getLast().level());
    assertEquals(2, engine.log("c1", "validator", 100).size(), "not what another agent did");
    assertTrue(engine.log("c1", "deployer", 100).isEmpty());
  }

  @Test
  void theAuditTellsHowAScheduledRunEndedAlsoAcrossARestart() {
    create(1, null, step("deployer"), step("researcher"), step("validator"));
    passHalfAnHour();
    assertEquals(List.of("queued"), outcomes());

    runs.end("researcher", Status.ok);
    restart();
    engine.tick();
    assertEquals(List.of("queued", "ok"), outcomes());
    end("validator", Status.timed_out);
    end("deployer", Status.cancelled);
    assertEquals(List.of("cancelled", "timed_out", "ok"), outcomes(), "an entry for each run, not two");
  }

  private List<String> outcomes() {
    return audit.recent(10).stream().map(AuditLog.Entry::outcome).toList();
  }

  // ── as the jobs of one agent ───────────────────────────────────────────────

  @Test
  void aScheduleOfOneStepIsAJobOfItsAgent() {
    ScheduledCron cron = new ScheduledCron(engine);
    create(1, null, null, step("researcher"), step("validator"));
    create(1, null, step("deployer"), step("researcher"));
    assertTrue(cron.list(HOST, "c1", "researcher").jobs().isEmpty(), "a job cannot say what these do");

    CronJobDto job = cron.create(HOST, "c1", "researcher",
        new CreateCronJobRequest("every 30m", "look around", "", "local", 3, List.of())).jobs().getFirst();
    assertEquals(List.of("researcher", "look around", "every 30m", "interval", "scheduled"),
        List.of(job.name(), job.prompt(), job.schedule(), job.scheduleKind(), job.state()));
    assertEquals(3, job.repeatTimes());
    assertTrue(cron.list(HOST, "c1", "validator").jobs().isEmpty());

    CronJobDto edited = cron.update(HOST, "c1", "researcher", job.id(),
        new UpdateCronJobRequest("0 9 * * *", null, "daily", null, null, null)).jobs().getFirst();
    assertEquals(List.of("daily", "look around", "0 9 * * *", "cron"),
        List.of(edited.name(), edited.prompt(), edited.schedule(), edited.scheduleKind()));
    assertEquals(Instant.parse("2026-03-02T09:00:00Z").toEpochMilli(), edited.nextRunAt());

    assertEquals("paused", cron.setEnabled(HOST, "c1", "researcher", job.id(), false).jobs().getFirst().state());
    assertEquals("running", cron.runNow(HOST, "c1", "researcher", job.id()).jobs().getFirst().state());
    assertThrows(ResourceConflictException.class, () -> cron.remove(HOST, "c1", "researcher", job.id()));
    end("researcher", Status.ok);
    assertEquals("ok", cron.setEnabled(HOST, "c1", "researcher", job.id(), true).jobs().getFirst().lastStatus());
    assertThrows(NoSuchElementException.class, () -> cron.remove(HOST, "c1", "validator", job.id()));
    assertTrue(cron.remove(HOST, "c1", "researcher", job.id()).jobs().isEmpty());
  }

  @Test
  void anEditKeepsWhatItDoesNotNameAndDoesNotWakeAPausedJob() {
    ScheduledCron cron = new ScheduledCron(engine);
    String id = cron.create(HOST, "c1", "researcher",
        new CreateCronJobRequest("every 30m", "look around", "daily", null, 3, null)).jobs().getFirst().id();
    engine.pause(id);

    CronJobDto edited = cron.update(HOST, "c1", "researcher", id,
        new UpdateCronJobRequest(null, "look closer", null, null, 5, null)).jobs().getFirst();
    assertEquals(List.of("daily", "look closer", "every 30m", "paused"),
        List.of(edited.name(), edited.prompt(), edited.schedule(), edited.state()));
    assertEquals(5, edited.repeatTimes());
    assertNull(edited.nextRunAt());

    assertThrows(NoSuchElementException.class, () -> cron.runNow(HOST, "c2", "researcher", id));
    assertThrows(NoSuchElementException.class,
        () -> cron.runNow(new DockerHostRef("elsewhere", "tcp://x"), "c1", "researcher", id));
    assertNull(edited.endReason());
    engine.stop(id, true);
    CronJobDto stopped = cron.list(HOST, "c1", "researcher").jobs().getFirst();
    assertEquals(List.of("done", "stopped"), List.of(stopped.state(), stopped.endReason()));
  }

  @Test
  void aJobThatIsOverSaysWhyAndCanOnlyBeDeleted() {
    ScheduledCron cron = new ScheduledCron(engine);
    String repeated = create(1, null, null, step("researcher"));
    String timed = create(null, "2026-03-01T10:40:00Z", null, step("validator"));
    String stopping = create(null, null, null, step("deployer"));
    passHalfAnHour();
    engine.stop(stopping, false);
    assertEquals("stopping", cron.list(HOST, "c1", "deployer").jobs().getFirst().state());
    for (String agent : List.of("researcher", "validator", "deployer")) end(agent, Status.ok);

    assertEquals(List.of("repeat", "until", "stopped"), Stream.of("researcher", "validator", "deployer")
        .map(agent -> cron.list(HOST, "c1", agent).jobs().getFirst().endReason()).toList());
    assertThrows(ResourceConflictException.class, () -> cron.runNow(HOST, "c1", "researcher", repeated));
    assertThrows(ResourceConflictException.class, () -> cron.setEnabled(HOST, "c1", "validator", timed, true));
    assertTrue(cron.remove(HOST, "c1", "researcher", repeated).jobs().isEmpty());
  }

  @Test
  void theAgentOfTheFinalStepIsNeededUntilTheEnd() {
    create(null, null, step("deployer"), step("researcher"));
    assertEquals(List.of("desk"), engine.using("c1", "deployer"));
    assertEquals(List.of(), engine.using("c1", "validator"));
    assertEquals(List.of(), engine.using("c2", "deployer"));
  }

  @Test
  void whatAJobHereCannotDoIsRefusedAndNotDropped() {
    ScheduledCron cron = new ScheduledCron(engine);
    for (CreateCronJobRequest wrong : List.of(
        new CreateCronJobRequest("every 30m", "x", null, "telegram", null, null),
        new CreateCronJobRequest("every 30m", "x", null, null, null, List.of("research")),
        new CreateCronJobRequest("every 30m", "x", null, null, 0, null),
        new CreateCronJobRequest("30m", "x", null, null, null, null),
        new CreateCronJobRequest("every 30m", " ", null, null, null, null))) {
      assertThrows(IllegalArgumentException.class,
          () -> cron.create(HOST, "c1", "researcher", wrong), wrong.toString());
    }
  }
}
