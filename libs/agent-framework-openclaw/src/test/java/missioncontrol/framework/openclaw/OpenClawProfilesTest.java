package missioncontrol.framework.openclaw;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.framework.AgentFramework.Capability;
import missioncontrol.framework.ContainerExec;
import missioncontrol.framework.ContainerExec.ExecResult;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.LogLineDto;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.framework.ProfileSpec;
import missioncontrol.framework.SkillFolder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The OpenClaw library against a scripted container. The config and log shapes here are copied
 * from a real {@code ghcr.io/openclaw/openclaw} 2026.12.18 container, not written from the docs.
 */
class OpenClawProfilesTest {

  private static final DockerHostRef HOST = new DockerHostRef("dh-test", "unix:///sock");
  private static final String CONFIG = """
      {
        "agents": {
          "defaults": { "model": { "primary": "anthropic/claude-sonnet-5-6" } },
          "entries": {
            "main": { "workspace": "/home/node/.openclaw/workspace" },
            "ops": {
              "name": "ops",
              "workspace": "/home/node/.openclaw/workspace-ops",
              "model": { "primary": "openai/gpt-5.5" }
            },
            "../evil": {}
          }
        },
        "mcp": { "servers": {
          "remote": { "url": "http://mcp:8000/mcp", "transport": "streamable-http",
                      "headers": { "Authorization": "Bearer t" } },
          "fs": { "command": "npx", "args": ["-y", "x"], "env": { "A": "b" } }
        } }
      }
      """;

  private final Map<String, String> files = new LinkedHashMap<>();
  private final List<List<String>> executed = new ArrayList<>();
  private OpenClawProfiles profiles;

  @BeforeEach
  void setUp() {
    ContainerExec exec = mock(ContainerExec.class);
    when(exec.runAsUser(any(), anyString(), anyString(), any(), anyString(),
        anyBoolean(), anyBoolean(), any(Duration.class)))
        .thenAnswer(call -> answer(call.getArgument(3)));
    profiles = new OpenClawProfiles(new OpenClawContainer(exec));
    files.put(OpenClawPaths.CONFIG_FILE, CONFIG);
  }

  /** Answers the framed multi-file read from {@link #files}; records everything else. */
  private ExecResult answer(List<String> command) {
    executed.add(command);
    if (!"sh".equals(command.get(0))) return new ExecResult(0, "", "");
    String script = command.get(2);
    StringBuilder out = new StringBuilder();
    if (script.contains("cat \"$f\" 2>/dev/null") && !script.contains("find \"$d\"")) {
      String marker = command.get(4);
      for (String path : command.subList(5, command.size())) {
        out.append(marker).append(path).append('\n').append(files.getOrDefault(path, ""));
      }
    } else if (script.contains("find \"$d\"")) {
      String marker = command.get(4);
      String name = command.get(6);
      for (String dir : command.subList(7, command.size())) {
        files.forEach((path, body) -> {
          if (path.startsWith(dir + "/") && ("*".equals(name) || path.endsWith("/" + name))) {
            out.append(marker).append(path).append('\n').append(body);
          }
        });
      }
    } else if (script.contains("printf '%s' \"$2\"")) {
      files.put(command.get(4), command.get(5));
    }
    return new ExecResult(0, out.toString(), "");
  }

  @Test
  void theDefaultProfileIsTheMainAgentAndUnusableIdsAreDropped() {
    List<AgentProfileDto> listed = profiles.list(HOST, "c1");
    assertEquals(List.of("default", "ops"), listed.stream().map(AgentProfileDto::name).toList());
  }

  @Test
  void aProfileCarriesItsModelDocumentsSkillsAndTheContainersMcpServers() {
    files.put("/home/node/.openclaw/workspace-ops/SOUL.md", "be terse");
    files.put("/home/node/.openclaw/.env", "# keys\nOPENAI_API_KEY=sk-abcdefgh1234\n");
    files.put("/home/node/.openclaw/workspace-ops/skills/triage/SKILL.md",
        "---\nname: triage\ndescription: \"Sort the inbox\"\n---\nbody");
    files.put("/home/node/.openclaw/skills/shared-one/SKILL.md", "no frontmatter");

    AgentProfileDto ops = profiles.get(HOST, "c1", "ops");

    assertEquals("openai", ops.provider());
    assertEquals("gpt-5.5", ops.model());
    assertEquals("...1234", ops.apiKeyMasked());
    assertEquals("/home/node/.openclaw/workspace-ops", ops.cwd());
    assertEquals("be terse", ops.soul());
    assertEquals(List.of("triage", "shared-one"), ops.skills().stream().map(s -> s.name()).toList());
    assertEquals("Sort the inbox", ops.skills().getFirst().description());
    assertEquals("workspace", ops.skills().getFirst().source());
    assertEquals(List.of("http", "stdio"), ops.mcp().stream().map(m -> m.transport()).toList());
    assertEquals("-y x", ops.mcp().get(1).args());
    assertFalse(ops.configYaml().contains("Bearer"), "only the agent's own entry is shown");
  }

  @Test
  void anAgentWithoutItsOwnModelFallsBackToTheDefaults() {
    AgentProfileDto main = profiles.get(HOST, "c1", "default");
    assertEquals("anthropic", main.provider());
    assertEquals("claude-sonnet-5-6", main.model());
  }

  @Test
  void aFreshContainerWithNoConfigFileStillHasItsDefaultAgent() {
    files.clear();
    assertEquals(List.of("default"), OpenClawProfiles.names(OpenClawProfiles.parseConfig("")));
    assertEquals(1, profiles.list(HOST, "c1").size());
  }

  @Test
  void namesThatCouldEscapeAPathOrCollideWithOpenClawsOwnAreRefused() {
    for (String bad : List.of("../x", "main", "openclaw", "a/b", "")) {
      assertThrows(IllegalArgumentException.class, () -> OpenClawPaths.agentId(bad), bad);
    }
    assertThrows(NoSuchElementException.class, () -> profiles.get(HOST, "c1", "ghost"));
    assertThrows(IllegalArgumentException.class,
        () -> SkillFolder.file("/w/skills", "s", "../../etc/passwd"));
    assertThrows(IllegalArgumentException.class,
        () -> SkillFolder.file("/w/skills", "s", "a/b/c/d"));
  }

  @Test
  void aCreateAddsTheAgentThenSetsItsModelAndKeepsOtherKeysInTheEnvFile() {
    files.put("/home/node/.openclaw/.env", "OPENAI_API_KEY=old\nOTHER=1\n");
    ProfileSpec spec = new ProfileSpec("c1", "research", "anthropic", "claude-haiku-5-5",
        "sk-ant-new", null, null, null);

    profiles.createProfileBare(HOST, spec);

    assertTrue(executed.contains(List.of("openclaw", "agents", "add", "research", "--workspace",
        "/home/node/.openclaw/workspace-research", "--non-interactive", "--json")));
    assertTrue(executed.contains(List.of("openclaw", "config", "set",
        "agents.entries.research.model.primary", "anthropic/claude-haiku-5-5")));
    assertEquals("OPENAI_API_KEY=old\nOTHER=1\nANTHROPIC_API_KEY=sk-ant-new\n",
        files.get("/home/node/.openclaw/.env"));
    assertEquals(List.of(), profiles.creating("c1"), "the creating window closes");
  }

  @Test
  void whatOpenClawCannotDoIsRefusedRatherThanFaked() {
    ProfileSpec clone = new ProfileSpec("c1", "copy", "anthropic", "m", null, "ops", null, null);
    assertThrows(UnsupportedOperationException.class, () -> profiles.createProfileBare(HOST, clone));
    assertThrows(UnsupportedOperationException.class, () -> profiles.listSessions(HOST, "c1", "ops", 200, 0));
    assertThrows(UnsupportedOperationException.class, () -> profiles.pause(HOST, "c1", "ops", ""));
    assertThrows(UnsupportedOperationException.class,
        () -> profiles.updateConfig(HOST, "c1", "ops", "{}"));
    assertThrows(IllegalArgumentException.class, () -> profiles.delete(HOST, "c1", "default"));
    OpenClawFramework framework = new OpenClawFramework(profiles);
    assertEquals(java.util.Set.of(Capability.SKILLS, Capability.MCP, Capability.LOGS),
        framework.capabilities());
    assertEquals(null, framework.cron());
  }

  @Test
  void anMcpDefinitionIsWrittenInOpenClawsShapeThroughItsOwnCli() {
    McpServerDefinition http = new McpServerDefinition("docs", McpServerDefinition.Transport.HTTP,
        "http://mcp:8000/mcp", null, null, true, Map.of("Authorization", "Bearer t"), null);

    profiles.addMcpServer(HOST, "c1", "ops", http);

    JsonNode written = OpenClawProfiles.parseConfig(executed.stream()
        .filter(c -> c.size() == 5 && "mcp".equals(c.get(1))).findFirst().orElseThrow().get(4));
    assertEquals("streamable-http", written.path("transport").asText());
    assertEquals("Bearer t", written.path("headers").path("Authorization").asText());
    assertThrows(NoSuchElementException.class,
        () -> profiles.removeMcpServer(HOST, "c1", "ops", "ghost"));
  }

  @Test
  void aSkillsFilesAreAllCheckedBeforeAnyIsWritten() {
    Map<String, String> skill = new LinkedHashMap<>();
    skill.put("SKILL.md", "---\ndescription: ok\n---\n");
    skill.put("../escape", "x");
    assertThrows(IllegalArgumentException.class,
        () -> profiles.installSkillFiles(HOST, "c1", "ops", "triage", skill));
    assertFalse(files.containsKey("/home/node/.openclaw/workspace-ops/skills/triage/SKILL.md"));
  }

  @Test
  void aGatewayLogLineKeepsItsSubsystemLevelAndTime() {
    LogLineDto line = OpenClawProfiles.logLine(
        "{\"0\":\"{\\\"subsystem\\\":\\\"gateway/ws\\\"}\",\"1\":\"client connected\","
            + "\"_meta\":{\"logLevelName\":\"INFO\"},\"time\":\"2026-12-23T00:59:15.787+00:00\"}");
    assertEquals("gateway/ws", line.source());
    assertEquals("client connected", line.msg());
    assertEquals("info", line.level());
    assertEquals(1797987555787L, line.ts());
    assertEquals("plain text", OpenClawProfiles.logLine("plain text").msg());
  }

  @Test
  void aDeployGetsAGatewayTokenAndSeedsOneAgentPerProfile() {
    OpenClawFramework framework = new OpenClawFramework(profiles);
    String token = framework.deployEnvironment().get("OPENCLAW_GATEWAY_TOKEN");
    assertEquals(64, token.length());
    assertFalse(token.equals(framework.deployEnvironment().get("OPENCLAW_GATEWAY_TOKEN")));
    assertEquals(List.of(), framework.bootstrapCommands(List.of()));
    assertEquals("ops", framework.bootstrapCommands(List.of("ops")).getFirst().get(3));
  }
}
