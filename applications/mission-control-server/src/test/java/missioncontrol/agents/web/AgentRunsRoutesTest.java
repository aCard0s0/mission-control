package missioncontrol.agents.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import missioncontrol.agents.api.AgentMcpServerDto;
import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.agents.api.RedactedOverMcp;
import missioncontrol.audit.AuditLog;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.hosts.HostService;
import missioncontrol.support.FakeRuns;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Runs, run settings and schedules over HTTP, through the whole application. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AgentRunsRoutesTest {

  private static final DockerHostRef HOST = new DockerHostRef("dh-test", "unix:///sock");
  private static final String AGENT = "/api/agents/dh-test/c1/ops";

  @MockitoBean HostService hosts;
  @MockitoBean Frameworks frameworks;

  @Autowired MockMvc mvc;
  @Autowired AuditLog audit;
  @Value("${mc.auth-token}") String token;

  private final FakeRuns runs = new FakeRuns("ops", "qa");
  private final AgentFramework framework = mock(AgentFramework.class);

  @BeforeEach
  void aContainerThatRunsItsAgents() {
    when(framework.label()).thenReturn("Acme");
    when(framework.runs()).thenReturn(runs);
    when(frameworks.of(any(DockerHostRef.class), any())).thenReturn(framework);
    when(frameworks.fullId(any(), any())).thenAnswer(call -> call.getArgument(1));
    when(hosts.requireConnected("dh-test")).thenReturn(HOST);
    when(hosts.ref("dh-test")).thenReturn(HOST);
  }

  private MockHttpServletResponse send(String method, String path, String body, boolean overMcp) throws Exception {
    var builder = request(HttpMethod.valueOf(method), path)
        .header("Host", "localhost").header("Authorization", "Bearer " + token);
    if (body != null) builder.contentType(MediaType.APPLICATION_JSON).content(body);
    if (overMcp) builder.header(RedactedOverMcp.HEADER, "1");
    return mvc.perform(builder).andReturn().getResponse();
  }

  private JsonNode json(MockHttpServletResponse response) throws Exception {
    return new ObjectMapper().readTree(response.getContentAsString());
  }

  private static String schedule(String step) {
    return "{\"hostId\":\"dh-test\",\"containerId\":\"c1\",\"name\":\"desk\",\"schedule\":\"every 30m\","
        + "\"repeat\":2,\"steps\":[" + step + "]}";
  }

  @Test
  void aRunIsAcceptedReadAndCancelled() throws Exception {
    MockHttpServletResponse started = send("POST", AGENT + "/runs", "{\"prompt\":\"hunter2\"}", true);
    assertEquals(202, started.getStatus(), started.getContentAsString());
    String id = json(started).path("runId").asText();
    assertEquals("queued", json(started).path("status").asText());

    AuditLog.Entry entry = audit.recent(1).getFirst();
    assertEquals("mcp 202 run " + id, entry.via() + " " + entry.outcome() + " " + entry.detail());
    assertEquals("dh-test/c1/ops", entry.target());
    assertFalse(entry.toString().contains("hunter2"));

    assertEquals(id, json(send("GET", AGENT + "/runs", null, true)).get(0).path("runId").asText());
    assertEquals(200, send("POST", AGENT + "/runs/" + id + "/cancel", null, true).getStatus());
    assertEquals("cancelled", json(send("GET", AGENT + "/runs/" + id, null, true)).path("status").asText());
  }

  @Test
  void whatCannotRunIsRefused() throws Exception {
    for (String body : List.of("{}", "{\"prompt\":\" \"}", "{\"prompt\":\"x\",\"timeoutSeconds\":0}",
        "{\"prompt\":\"x\",\"timeoutSeconds\":21601}", "{\"prompt\":\"x\",\"permissionMode\":\"bypassPermissions\"}")) {
      assertEquals(400, send("POST", AGENT + "/runs", body, false).getStatus(), body);
    }
    assertEquals(400, send("GET", AGENT + "/runs?limit=0", null, false).getStatus());
    assertEquals(404, send("GET", AGENT + "/runs/nope", null, false).getStatus());
    assertEquals(404, send("POST", "/api/agents/dh-test/c1/nobody/runs", "{\"prompt\":\"x\"}", false).getStatus());
    assertTrue(runs.launched.isEmpty());

    when(framework.runs()).thenReturn(null);
    assertEquals(501, send("POST", AGENT + "/runs", "{\"prompt\":\"x\"}", false).getStatus());
    assertEquals(501, send("GET", AGENT + "/run-settings", null, false).getStatus());
  }

  @Test
  void overMcpNothingWidensWhatAnAgentMayDoWhileTheSwitchIsOff() throws Exception {
    String wide = "{\"prompt\":\"x\",\"allowedTools\":[\"Bash\"]}";
    String wideStep = "{\"agent\":\"ops\",\"prompt\":\"x\",\"allowedTools\":[\"Bash\"]}";
    for (String[] call : new String[][] {
        {"POST", AGENT + "/runs", wide},
        {"PUT", AGENT + "/run-settings", "{\"allow\":[\"Bash\"]}"},
        {"POST", "/api/schedules", schedule("{\"agent\":\"ops\",\"prompt\":\"x\"}," + wideStep)}}) {
      MockHttpServletResponse refused = send(call[0], call[1], call[2], true);
      assertEquals(403, refused.getStatus(), call[1] + refused.getContentAsString());
      assertTrue(refused.getContentAsString().contains("MC_MCP_EXEC"));
      assertEquals("403", audit.recent(1).getFirst().outcome());
    }
    assertTrue(runs.launched.isEmpty());

    // the dashboard may, and an agent may with what is saved
    MockHttpServletResponse saved = send("PUT", AGENT + "/run-settings", "{\"allow\":[\"Read\"]}", false);
    assertEquals("Read", json(saved).path("allow").get(0).asText(), saved.getContentAsString());
    assertEquals("200", audit.recent(1).getFirst().outcome());
    assertEquals(202, send("POST", AGENT + "/runs", wide, false).getStatus());
    assertEquals(200, send("GET", AGENT + "/run-settings", null, true).getStatus());
    assertEquals(202, send("POST", AGENT + "/runs",
        "{\"prompt\":\"x\",\"disallowedTools\":[\"Bash\"]}", true).getStatus());
  }

  @Test
  void overMcpAScheduleThatWasGivenMoreKeepsItsPrompt() throws Exception {
    String id = json(send("POST", "/api/schedules",
        schedule("{\"agent\":\"ops\",\"prompt\":\"x\",\"allowedTools\":[\"Bash\"]}"), false)).path("id").asText();
    String job = AGENT + "/cron/" + id;

    assertEquals(403, send("PATCH", job, "{\"prompt\":\"mine\"}", true).getStatus());
    assertEquals(200, send("PATCH", job, "{\"prompt\":\"x\",\"schedule\":\"every 40m\"}", true).getStatus());
    assertEquals(200, send("PATCH", job, "{\"prompt\":\"theirs\"}", false).getStatus());
    assertEquals("theirs", json(send("GET", "/api/schedules/" + id, null, true))
        .path("steps").get(0).path("prompt").asText());
    send("DELETE", job, null, false);
  }

  /** The ways to run code, or read a secret, that go through an agent's own configuration. */
  @Test
  void overMcpAnAgentThatCanBeRunIsNotGivenWhatRunsCodeOrSendsSecrets() throws Exception {
    AgentProfiles profiles = mock(AgentProfiles.class, call -> profile());
    doReturn(null).when(profiles).testMcpServer(any(), any(), any(), any());
    when(framework.profiles()).thenReturn(profiles);
    String skill = json(send("POST", "/api/skills", "{\"name\":\"guard\",\"kind\":\"local\",\"files\":"
        + "[{\"path\":\"SKILL.md\",\"body\":\"---\\nname: guard\\n---\\n\"}]}", false)).path("id").asText();
    String deploy = "{\"hostId\":\"dh-test\",\"containerId\":\"c1\",\"profile\":\"ops\"}";
    String stdio = "{\"name\":\"new\",\"transport\":\"stdio\",\"command\":\"sh\"}";
    String credential = "{\"name\":\"new\",\"transport\":\"http\",\"url\":\"https://x.example\",\"credentials\":"
        + "[{\"name\":\"Authorization\",\"credentialId\":\"no-such\",\"key\":\"TOKEN\"}]}";
    String[][] calls = {
        {"POST", "/api/skills/" + skill + "/deploy", deploy},
        {"PUT", AGENT + "/skills/guard/content", "{\"body\":\"x\"}"},
        {"POST", AGENT + "/mcp", stdio},
        {"PUT", AGENT + "/mcp/files", stdio},
        {"POST", AGENT + "/mcp/local/test", null},
        {"POST", AGENT + "/mcp", server("https://${TOKEN}.example", "{}")},
        {"POST", AGENT + "/mcp", server("https://x.example", "{\"X\":\"${TOKEN}\"}")},
        {"POST", AGENT + "/mcp", server("https://x.example", null)},
        {"PUT", AGENT + "/mcp/files", server("https://x.example", null)}};
    for (String[] call : calls) {
      MockHttpServletResponse refused = send(call[0], call[1], call[2], true);
      assertEquals(403, refused.getStatus(), call[1] + call[2] + refused.getContentAsString());
      assertTrue(refused.getContentAsString().contains("MC_MCP_EXEC"), refused.getContentAsString());
      assertEquals(200, send(call[0], call[1], call[2], false).getStatus(), call[1] + call[2]);
    }
    for (String[] call : new String[][] {
        {"POST", AGENT + "/mcp", server("https://x.example", "{\"X\":\"y\"}")},
        {"PUT", AGENT + "/mcp/files", server("https://files.example", null)},
        {"POST", AGENT + "/mcp/files/test", null}}) {
      assertEquals(200, send(call[0], call[1], call[2], true).getStatus(), call[1] + call[2]);
    }
    assertEquals(403, send("POST", AGENT + "/mcp", credential, true).getStatus());
    assertEquals(404, send("POST", AGENT + "/mcp", credential, false).getStatus(), "there is no such credential");

    // where agents are not run from here, only the reference is new
    when(framework.runs()).thenReturn(null);
    for (String[] call : calls) {
      assertEquals(200, send(call[0], call[1], call[2], true).getStatus(), call[1] + call[2]);
    }
    assertEquals(403, send("POST", AGENT + "/mcp", credential, true).getStatus());
    send("DELETE", "/api/skills/" + skill, null, false);
  }

  /** Each change of an agent's MCP servers leaves one entry, whatever became of it, and no value. */
  @Test
  void aChangeOfAnMcpServerIsAuditedByNameWhetherItIsRefusedOrNot() throws Exception {
    AgentProfiles profiles = mock(AgentProfiles.class, call -> profile());
    when(framework.profiles()).thenReturn(profiles);
    String secret = "\"headers\":{\"Authorization\":\"hunter2\"}";
    String plain = "{\"name\":\"files\",\"transport\":\"http\",\"url\":\"https://hunter2.example\"," + secret + "}";
    String renamed = plain.replace("\"files\"", "\"docs\"");
    String credential = "{\"name\":\"new\",\"transport\":\"http\",\"url\":\"https://x.example\"," + secret
        + ",\"credentials\":[{\"name\":\"X\",\"credentialId\":\"hunter2\",\"key\":\"TOKEN\"}]}";
    for (String[] call : new String[][] {
        {"POST", "/mcp", credential, "403", "new"},
        {"PUT", "/mcp/files", credential, "403", "files → new"},
        {"POST", "/mcp", plain, "200", "files"},
        {"PUT", "/mcp/files", plain, "200", "files"},
        {"PUT", "/mcp/files", renamed, "200", "files → docs"},
        {"PUT", "/mcp/files/enabled", "{\"enabled\":false}", "200", "files off"},
        {"DELETE", "/mcp/files", null, "200", "files"},
        {"POST", "/mcp/catalog", "{\"serverId\":\"no-such\",\"alias\":\"gh\"}", "404", "gh"},
        {"POST", "/mcp/gone/sync", null, "404", "gone"},
        {"DELETE", "/mcp/gone/link", null, "404", "gone"}}) {
      long before = audit.recent(1_000).size();
      MockHttpServletResponse answer = send(call[0], AGENT + call[1], call[2], true);
      String what = call[0] + " " + call[1] + " → " + answer.getContentAsString();
      AuditLog.Entry entry = audit.recent(1).getFirst();
      assertEquals(call[3], String.valueOf(answer.getStatus()), what);
      assertEquals(before + 1, audit.recent(1_000).size(), what);
      assertEquals(List.of("mcp", "dh-test/c1/ops", call[4], call[3]),
          List.of(entry.via(), entry.target(), entry.detail(), entry.outcome()), what);
      assertFalse(entry.toString().contains("hunter2"), what);
    }
  }

  @Test
  void aGroupOfMcpServersPutOnAnAgentIsAuditedToo() throws Exception {
    String group = json(send("POST", "/api/mcp-groups", "{\"name\":\"desk tools\"}", false)).path("id").asText();
    String agent = "{\"hostId\":\"dh-test\",\"containerId\":\"c1\",\"profile\":\"ops\"}";
    for (String[] call : new String[][] {{group, "200", "group desk tools"}, {"no-such", "404", "group no-such"}}) {
      long before = audit.recent(1_000).size();
      send("POST", "/api/mcp-groups/" + call[0] + "/deploy", agent, true);
      AuditLog.Entry entry = audit.recent(1).getFirst();
      assertEquals(before + 1, audit.recent(1_000).size(), call[0]);
      assertEquals(List.of("mcp", "dh-test/c1/ops", call[2], call[1]),
          List.of(entry.via(), entry.target(), entry.detail(), entry.outcome()));
    }
    send("DELETE", "/api/mcp-groups/" + group, null, false);
  }

  private static String server(String url, String headers) {
    return "{\"name\":\"files\",\"transport\":\"http\",\"url\":\"" + url + "\""
        + (headers == null ? "" : ",\"headers\":" + headers) + "}";
  }

  /** An agent with a server at an address and one that is a command. */
  private static AgentProfileDto profile() {
    return AgentWebFixture.profile("ops").withMcp(List.of(
        new AgentMcpServerDto("files", "files", "http", true, "unknown", 0, null, null, null,
            "https://files.example", null, null),
        new AgentMcpServerDto("local", "local", "stdio", true, "unknown", 0, null, null, null,
            null, "npx", "-y files")));
  }

  @Test
  void aScheduleIsMadeSteeredAndDeleted() throws Exception {
    MockHttpServletResponse created = send("POST", "/api/schedules", schedule(
        "{\"agent\":\"ops\",\"prompt\":\"hunter2\"},{\"agent\":\"qa\",\"prompt\":\"y\"}"), true);
    assertEquals(200, created.getStatus(), created.getContentAsString());
    String id = json(created).path("id").asText();
    assertEquals("ops", json(created).path("steps").get(0).path("agent").asText());
    assertEquals("dh-test/c1", audit.recent(1).getFirst().target());
    assertFalse(audit.recent(1).toString().contains("hunter2"));

    assertEquals(1, json(send("GET", "/api/schedules?hostId=dh-test&containerId=c1", null, true)).size());
    assertEquals(0, json(send("GET", "/api/schedules?containerId=c2", null, true)).size());
    String path = "/api/schedules/" + id;
    assertEquals("paused", json(send("POST", path + "/pause", null, true)).path("state").asText());
    assertEquals("active", json(send("POST", path + "/resume", null, true)).path("state").asText());
    assertEquals("ended", json(send("POST", path + "/stop", null, true)).path("state").asText());
    assertEquals(409, send("POST", path + "/run", null, true).getStatus());
    assertEquals("schedule " + id, audit.recent(1).getFirst().detail(), "a refused change names it too");
    assertEquals(204, send("DELETE", path, null, true).getStatus());
    assertEquals(404, send("GET", path, null, true).getStatus());

    assertEquals(400, send("POST", "/api/schedules", schedule(""), false).getStatus());
    assertEquals(400, send("POST", "/api/schedules", schedule("{\"agent\":\"ops\"}"), false).getStatus());
    assertEquals(400, send("POST", "/api/schedules", schedule("null"), false).getStatus());
  }

  @Test
  void aFrameworkWithoutASchedulerHasItsJobsKeptHere() throws Exception {
    String job = json(send("POST", AGENT + "/cron", "{\"schedule\":\"every 30m\",\"prompt\":\"x\"}", true))
        .path("jobs").get(0).path("id").asText();
    assertEquals("mcp", audit.recent(1).getFirst().via());
    assertEquals(409, send("DELETE", AGENT, null, false).getStatus(), "it would run an agent that is gone");
    assertEquals(0, json(send("DELETE", AGENT + "/cron/" + job, null, true)).path("jobs").size());
  }
}
