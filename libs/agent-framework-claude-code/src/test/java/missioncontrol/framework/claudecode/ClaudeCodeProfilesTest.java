package missioncontrol.framework.claudecode;

import static missioncontrol.framework.claudecode.LocalContainer.HOST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import missioncontrol.agents.api.AgentAuthDto;
import missioncontrol.agents.api.AgentMcpServerDto;
import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.agents.api.ContainerActivityDto;
import missioncontrol.agents.api.EnvEntry;
import missioncontrol.framework.AgentFramework.Capability;
import missioncontrol.framework.ContainerExec.ExecResult;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.framework.McpServerDefinition.Transport;
import missioncontrol.framework.ProfileSpec;
import missioncontrol.framework.ResourceConflictException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The library against real files; see {@link LocalContainer} for what is played. */
class ClaudeCodeProfilesTest {

  private static final String OPS = "/data/profiles/ops";

  @TempDir
  Path root;

  private LocalContainer container;
  private ClaudeCodeProfiles profiles;
  private ClaudeCodeSetup setup;
  private ClaudeCodeFramework framework;

  @BeforeEach
  void aDeployedContainerWithOneSeedAgent() throws Exception {
    container = new LocalContainer(root);
    ClaudeCodeContainer files = new ClaudeCodeContainer(container);
    ClaudeCodeSettings settings = new ClaudeCodeSettings(files);
    profiles = new ClaudeCodeProfiles(files, settings, new ClaudeCodeSessions(files),
        new ClaudeCodeLogin(files), new ClaudeCodeRuns(files, settings));
    setup = new ClaudeCodeSetup(files, settings);
    framework = new ClaudeCodeFramework(profiles, setup, new ClaudeCodeFiles(files),
        new ClaudeCodeRuns(files, settings));
    // as the image has it: the directory is there, the agent is not
    Files.createDirectories(container.file("/data/profiles/default"));
    for (List<String> command : framework.bootstrapCommands(List.of("ops"))) {
      assertEquals(0, run(command).exitCode());
    }
  }

  private ExecResult run(List<String> command) {
    return container.runAsUser(HOST, "c1", "node", command, "test", false, false, null);
  }

  private static ProfileSpec spec(String name, String provider, String model, String key) {
    return new ProfileSpec("c1", name, provider, model, key, null, null, null);
  }

  private static McpServerDefinition remote(String name, String url, Map<String, String> headers) {
    return new McpServerDefinition(name, Transport.HTTP, url, null, List.of(), null, headers, null);
  }

  // ── inventory and lifecycle ────────────────────────────────────────────────

  @Test
  void theDefaultAgentComesFirstAndADirectoryThatIsNoNameIsDropped() throws Exception {
    Files.createDirectories(container.file("/data/profiles/.trash"));
    Files.createDirectories(container.file("/data/profiles/alpha"));

    List<AgentProfileDto> listed = profiles.list(HOST, "c1");

    assertEquals(List.of("default", "alpha", "ops"),
        listed.stream().map(AgentProfileDto::name).toList());
    assertEquals("anthropic", listed.getFirst().provider());
    assertEquals("", listed.getFirst().model(), "no model set is the account's default, not a guess");
    assertEquals("/data/workspace", listed.getFirst().cwd());
  }

  @Test
  void aCreateSetsTheModelAndKeepsTheKeyOutOfEverythingShown() throws Exception {
    AgentProfileDto made =
        profiles.create(HOST, spec("research", "Anthropic", "claude-haiku-5-5", "sk-ant-secret-1234"));

    assertEquals("claude-haiku-5-5", made.model());
    assertEquals("...1234", made.apiKeyMasked());
    assertFalse(made.toString().contains("sk-ant-secret"), made.toString());
    String settings = container.read("/data/profiles/research/settings.json");
    assertFalse(settings.contains("sk-ant-secret"), settings);
    assertTrue(settings.contains("/data/profiles/research/.api-key"), settings);
    assertTrue(settings.contains("autoMemoryDirectory"), settings);
    Path key = container.file("/data/profiles/research/.api-key");
    assertEquals("sk-ant-secret-1234", Files.readString(key));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key)));
    assertEquals(List.of(), profiles.creating("c1"), "the creating window closes");
  }

  @Test
  void aSecondCreateOfTheSameNameLeavesTheFirstAlone() throws Exception {
    profiles.updateSoul(HOST, "c1", "ops", "be terse");
    assertThrows(ResourceConflictException.class,
        () -> profiles.createProfileBare(HOST, spec("ops", null, null, null)));
    assertEquals(1, run(ClaudeCodeProfiles.createCommand("ops")).exitCode());
    assertEquals("be terse", container.read(OPS + "/CLAUDE.md"));
  }

  @Test
  void whatClaudeCodeCannotRunOnIsRefusedBeforeAnythingIsMade() {
    assertThrows(IllegalArgumentException.class,
        () -> profiles.createProfileBare(HOST, spec("x1", "openai", "gpt-5.5", null)));
    assertThrows(UnsupportedOperationException.class, () -> profiles.createProfileBare(HOST,
        new ProfileSpec("c1", "x1", null, null, null, "ops", null, null)));
    assertThrows(UnsupportedOperationException.class, () -> profiles.createProfileBare(HOST,
        new ProfileSpec("c1", "x1", null, null, null, null, "https://gateway.test/v1", null)));
    assertFalse(Files.exists(container.file("/data/profiles/x1")));
  }

  @Test
  void aCreateThatFailsHalfwayIsRolledBack() {
    assertThrows(IllegalArgumentException.class,
        () -> profiles.createProfileBare(HOST, spec("half", "", "", "two\nlines")));
    assertFalse(Files.exists(container.file("/data/profiles/half")));
  }

  @Test
  void aDeleteTakesTheAgentAndNeverTheWorkspaceOrTheDefault() throws Exception {
    container.write("/data/workspace/repo/file", "work");
    profiles.delete(HOST, "c1", "ops");
    profiles.delete(HOST, "c1", "ops");
    assertFalse(Files.exists(container.file(OPS)));
    assertTrue(Files.exists(container.file("/data/workspace/repo/file")));
    assertThrows(IllegalArgumentException.class, () -> profiles.delete(HOST, "c1", "default"));
    assertThrows(IllegalArgumentException.class, () -> profiles.delete(HOST, "c1", "../workspace"));
  }

  @Test
  void aWriteToAnUnknownAgentDoesNotMakeOne() {
    for (Runnable write : List.<Runnable>of(
        () -> profiles.updateSoul(HOST, "c1", "ghost", "x"),
        () -> profiles.configureModel(HOST, spec("ghost", null, "m", null)),
        () -> profiles.configureModel(HOST, spec("ghost", null, null, "k")),
        () -> profiles.setWorkingDir(HOST, "c1", "ghost", "/"),
        () -> setup.putEnv(HOST, "c1", "ghost", List.of(new EnvEntry("ANTHROPIC_API_KEY", "k"))),
        () -> profiles.setSkillEnabled(HOST, "c1", "ghost", "s", false),
        () -> profiles.addMcpServer(HOST, "c1", "ghost", remote("a", "http://a", null)))) {
      assertThrows(NoSuchElementException.class, write::run);
    }
    assertFalse(Files.exists(container.file("/data/profiles/ghost")));
  }

  @Test
  void theWorkingDirHasToExist() throws Exception {
    IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
        () -> profiles.setWorkingDir(HOST, "c1", "ops", "/opt/data-of-another-framework"));
    assertTrue(refused.getMessage().contains("/opt/data-of-another-framework"));
    assertThrows(IllegalArgumentException.class,
        () -> profiles.setWorkingDir(HOST, "c1", "ops", "relative"));

    container.write("/data/workspace/repo/file", "work");
    profiles.setWorkingDir(HOST, "c1", "ops", "/data/workspace/repo");
    assertEquals("/data/workspace/repo", profiles.get(HOST, "c1", "ops").cwd());
  }

  // ── settings ───────────────────────────────────────────────────────────────

  @Test
  void aSettingsEditKeepsWhatIsNotOursAndNeverOverwritesAFileItCannotRead() throws Exception {
    container.write(OPS + "/settings.json", "{\"permissions\":{\"allow\":[\"Bash(ls)\"]}}");
    profiles.configureModel(HOST, spec("ops", "auto", "claude-opus-5-6", null));
    assertTrue(container.read(OPS + "/settings.json").contains("Bash(ls)"));

    container.write(OPS + "/settings.json", "{ broken sk-ant-x");
    IllegalStateException failure = assertThrows(IllegalStateException.class,
        () -> profiles.configureModel(HOST, spec("ops", null, "m", null)));
    assertFalse(failure.getMessage().contains("sk-ant-x"));
    assertEquals("{ broken sk-ant-x", container.read(OPS + "/settings.json"));
  }

  @Test
  void anAgentWhoseFilesCannotBeReadIsStillListedWithTheOthers() throws Exception {
    container.write(OPS + "/settings.json", "{ broken sk-ant-x");
    container.write(OPS + "/.claude.json", "{\"mcpServers\":");

    List<AgentProfileDto> listed = profiles.list(HOST, "c1");

    assertEquals(List.of("default", "ops"), listed.stream().map(AgentProfileDto::name).toList());
    AgentProfileDto ops = listed.getLast();
    assertTrue(ops.configYaml().contains("not valid JSON"), ops.configYaml());
    assertFalse(ops.toString().contains("sk-ant-x"), ops.toString());
    assertEquals(List.of(), ops.mcp());
  }

  @Test
  void aBlueprintsVariablesGoToTheKeyFileOrTheEnvAndAreShownMasked() throws Exception {
    setup.putEnv(HOST, "c1", "ops", List.of(
        new EnvEntry("ANTHROPIC_API_KEY", "sk-ant-secret-9876"),
        new EnvEntry("GITHUB_TOKEN", "ghp_secret_abcd")));

    assertEquals("sk-ant-secret-9876", container.read(OPS + "/.api-key"));
    assertTrue(setup.setup(HOST, "c1", "ops").apiKeys().getFirst().set());
    String shown = profiles.get(HOST, "c1", "ops").configYaml();
    assertTrue(shown.contains("GITHUB_TOKEN"), shown);
    assertFalse(shown.contains("ghp_secret"), shown);
  }

  // ── skills ─────────────────────────────────────────────────────────────────

  @Test
  void aSkillIsAFolderThatCanBeSwitchedOffAndComesBackOn() throws Exception {
    AgentProfileDto installed = profiles.installSkillFiles(HOST, "c1", "ops", "triage", Map.of(
        "SKILL.md", "---\nname: triage\ndescription: Sort the inbox\n---\nbody",
        "scripts/run.sh", "echo hi"));
    assertEquals("Sort the inbox", installed.skills().getFirst().description());
    assertTrue(installed.skills().getFirst().enabled());
    assertEquals(Set.of("SKILL.md", "scripts/run.sh"),
        profiles.readSkillFiles(HOST, "c1", "ops", "triage").files().keySet());

    assertFalse(profiles.setSkillEnabled(HOST, "c1", "ops", "triage", false)
        .skills().getFirst().enabled());
    assertEquals(List.of(), profiles.uninstallSkill(HOST, "c1", "ops", "triage").skills());
    assertTrue(profiles.installSkillFiles(HOST, "c1", "ops", "triage", Map.of("SKILL.md", "x"))
        .skills().getFirst().enabled(), "a reinstall does not inherit the old switch");
    assertThrows(NoSuchElementException.class,
        () -> profiles.updateSkillContent(HOST, "c1", "ops", "ghost", "x"));
  }

  // ── login ──────────────────────────────────────────────────────────────────

  @Test
  void aNewAgentSaysItIsSignedOut() {
    AgentProfileDto created = profiles.create(HOST, spec("new", "anthropic", "", null));

    assertEquals(new AgentAuthDto(false, null, null), created.auth());
  }

  @Test
  void aLoginIsReportedWithoutTheAccountBehindIt() throws Exception {
    container.write("/data/.fake/auth", """
        {"loggedIn":true,"authMethod":"claude.ai","subscriptionType":"max",
         "email":"someone@example.com","orgId":"org-1","orgName":"Someone's Organization"}""");

    AgentProfileDto agent = profiles.get(HOST, "c1", "ops");

    assertEquals(new AgentAuthDto(true, "claude.ai", "max"), agent.auth());
    assertFalse(agent.toString().contains("example.com") || agent.toString().contains("Organization"));
    assertEquals(agent.auth(), agent.withMcp(List.of()).auth(), "the catalog overlay keeps it");
  }

  @Test
  void claudeIsAskedAgainOnlyOnceTheAgentsLoginFilesChange() throws Exception {
    // the dashboard lists every agent each few seconds, and each question starts Claude Code
    profiles.list(HOST, "c1");
    profiles.list(HOST, "c1");
    assertEquals(2, statusCalls(), "once for each of two agents");

    container.write("/data/.fake/auth", "{\"loggedIn\":true,\"authMethod\":\"claude.ai\"}");
    container.write(OPS + "/.credentials.json", "{}");

    assertTrue(profiles.get(HOST, "c1", "ops").auth().signedIn());
    assertEquals(3, statusCalls());
  }

  @Test
  void anAnswerThatIsNotAStatusIsUnknownRatherThanSignedOut() throws Exception {
    container.write("/data/.fake/auth", "{\"error\":\"no\"}");

    assertNull(profiles.get(HOST, "c1", "ops").auth());
  }

  @Test
  void aStatusThatNeverComesIsUnknownAndNotAskedForAgainAtOnce() throws Exception {
    container.write("/data/.fake/auth", "hangs");
    // a second stands for however many the script allows
    container.write("/bin/timeout", "#!/bin/sh\nshift; exec perl -e 'alarm 1; exec @ARGV' \"$@\"\n");

    assertEquals(2, profiles.list(HOST, "c1").size());
    long asked = statusCalls();
    assertNull(profiles.get(HOST, "c1", "ops").auth());

    assertEquals(asked, statusCalls());
  }

  @Test
  void agentsAreListedWithWhatWasLastHeardWhenTheQuestionFails() throws Exception {
    container.write("/data/.fake/auth", "{\"loggedIn\":true,\"authMethod\":\"claude.ai\"}");
    assertTrue(profiles.get(HOST, "c1", "ops").auth().signedIn());

    container.failing = "auth status";
    List<AgentProfileDto> agents = profiles.list(HOST, "c1");

    assertEquals(2, agents.size());
    assertEquals(1, agents.stream().filter(agent -> agent.auth() != null).count(), "only ops was asked before");
  }

  private long statusCalls() throws Exception {
    return container.claude().stream().filter(call -> call.contains("auth")).count();
  }

  // ── MCP servers ────────────────────────────────────────────────────────────

  @Test
  void anMcpServerIsWrittenThroughClaudesOwnCliAndUneditedHeadersSurviveAnUpdate() throws Exception {
    profiles.addMcpServer(HOST, "c1", "ops",
        remote("docs", "http://mcp:8000/mcp", Map.of("Authorization", "Bearer t")));
    assertEquals(List.of("mcp", "add-json", "--scope", "user", "docs"),
        container.claude().stream().filter(call -> call.contains("add-json")).findFirst()
            .orElseThrow().subList(0, 5));

    AgentMcpServerDto updated = profiles.updateMcpServer(HOST, "c1", "ops", "docs",
        remote("docs2", "http://mcp:9000/mcp", null)).mcp().getFirst();

    assertEquals("docs2", updated.name());
    assertEquals("http://mcp:9000/mcp", updated.url());
    assertTrue(container.read(OPS + "/.claude.json").contains("Bearer t"));
    assertFalse(updated.toString().contains("Bearer"), "headers are never shown");

    McpServerDefinition stdio = new McpServerDefinition("docs2", Transport.STDIO, null, "npx",
        List.of("-y", "x"), null, null, null);
    AgentMcpServerDto local = profiles.updateMcpServer(HOST, "c1", "ops", "docs2", stdio).mcp().getFirst();
    assertEquals("stdio", local.transport());
    assertEquals("-y x", local.args());
    assertNull(local.url());
    assertFalse(container.read(OPS + "/.claude.json").contains("Bearer t"),
        "another kind of server does not inherit them");
  }

  @Test
  void aRefusedUpdatePutsTheOldServerBack() throws Exception {
    profiles.addMcpServer(HOST, "c1", "ops",
        remote("docs", "http://good", Map.of("Authorization", "Bearer t")));
    container.write("/data/.fake/refused", "http://bad");

    IllegalStateException failure = assertThrows(IllegalStateException.class,
        () -> profiles.updateMcpServer(HOST, "c1", "ops", "docs", remote("docs", "http://bad", null)));

    assertFalse(failure.getMessage().contains("Bearer"), failure.getMessage());
    assertEquals("http://good", profiles.get(HOST, "c1", "ops").mcp().getFirst().url());
  }

  @Test
  void anMcpWriteThatCannotWorkIsRefusedBeforeAnythingIsRemoved() throws Exception {
    profiles.addMcpServer(HOST, "c1", "ops", remote("one", "http://1", null));
    profiles.addMcpServer(HOST, "c1", "ops", remote("two", "http://2", null));
    int before = container.claude().size();

    assertThrows(ResourceConflictException.class,
        () -> profiles.updateMcpServer(HOST, "c1", "ops", "one", remote("two", "http://3", null)));
    for (String bad : List.of("a.b", "--help", "a b")) {
      assertThrows(IllegalArgumentException.class,
          () -> profiles.updateMcpServer(HOST, "c1", "ops", "one", remote(bad, "http://3", null)), bad);
    }
    assertThrows(UnsupportedOperationException.class, () -> profiles.updateMcpServer(HOST, "c1", "ops",
        "one", new McpServerDefinition("one", Transport.HTTP, "http://3", null, List.of(), false, null, null)));
    assertThrows(NoSuchElementException.class,
        () -> profiles.removeMcpServer(HOST, "c1", "ops", "three"));

    assertEquals(before, container.claude().size());
    assertEquals(1, profiles.removeMcpServer(HOST, "c1", "ops", "one").mcp().size());
  }

  // ── framework ──────────────────────────────────────────────────────────────

  @Test
  void onlyASessionInTheMiddleOfATurnCountsAsWork() throws Exception {
    container.write("/data/.fake/agents", "[{\"status\":\"busy\"},{\"status\":\"idle\"}]");
    ContainerActivityDto busy = profiles.activity(HOST, "c1");
    assertEquals(2, busy.activeAgents(), "one in each of two agents");
    assertEquals(List.of("default", "ops"), busy.busyProfiles());

    container.write("/data/.fake/agents", "error: unknown option");
    assertEquals(List.of("default", "ops"), profiles.activity(HOST, "c1").unreadable());
  }

  @Test
  void theFrameworkOffersOnlyWhatItDoes() {
    assertEquals(Set.of(Capability.SKILLS, Capability.MCP, Capability.SESSIONS, Capability.LOGS,
        Capability.FILES, Capability.RUNS), framework.capabilities());
    assertNull(framework.cron());
    assertNull(framework.webhooks());
    assertEquals(List.of("sh", "-c"), framework.readinessCommand(List.of("ops")).subList(0, 2));
    assertThrows(UnsupportedOperationException.class, () -> profiles.pause(HOST, "c1", "ops", ""));
    assertThrows(UnsupportedOperationException.class,
        () -> profiles.updateConfig(HOST, "c1", "ops", "{}"));
    assertThrows(UnsupportedOperationException.class,
        () -> profiles.deleteSession(HOST, "c1", "ops", "s"));
  }
}
