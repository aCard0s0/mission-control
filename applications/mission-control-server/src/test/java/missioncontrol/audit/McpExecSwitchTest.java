package missioncontrol.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;
import missioncontrol.agents.RoutedFiles;
import missioncontrol.agents.api.FileWrittenDto;
import missioncontrol.agents.api.RedactedOverMcp;
import missioncontrol.docker.DockerExecService;
import missioncontrol.docker.DockerExecService.Captured;
import missioncontrol.docker.Frameworks;
import missioncontrol.errors.RefusedException;
import missioncontrol.framework.AgentFiles;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.RuntimeSpec;
import missioncontrol.hosts.HostService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The routes that run commands and change files, through the whole application with the daemon
 * mocked: what {@code MC_MCP_EXEC} lets through, and what the audit log keeps of it.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class McpExecSwitchTest {

  private static final String CONTAINER = "/api/containers/dh-test/c1";
  private static final DockerHostRef HOST = new DockerHostRef("dh-test", "unix:///sock");
  private static final String EXEC = "{\"command\":[\"sh\",\"-c\",\"echo hunter2\"],\"stdin\":\"hunter3\"}";
  private static final String WRITE = "{\"path\":\"board/a.md\",\"content\":\"hunter4\"}";

  @MockitoBean HostService hosts;
  @MockitoBean Frameworks frameworks;
  @MockitoBean DockerExecService exec;
  @MockitoBean RoutedFiles files;

  @Autowired MockMvc mvc;
  @Autowired AuditLog log;
  @Value("${mc.auth-token}") String token;

  @BeforeEach
  void aConnectedHostWithAnAgentContainer() {
    AgentFramework framework = mock(AgentFramework.class);
    when(framework.runtime()).thenReturn(
        new RuntimeSpec("acme/agent", "/data", "node", List.of("run"), List.of(), null, List.of()));
    when(hosts.requireConnected("dh-test")).thenReturn(HOST);
    when(frameworks.require(HOST, "c1")).thenReturn(framework);
    when(exec.capture(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(new Captured(0, "out", "", false, false, 12));
    when(files.write(any(), any(), any(), any(), any(), any()))
        .thenReturn(new FileWrittenDto("/data/workspace/board/a.md", 7, "0".repeat(64), "0644"));
  }

  MockHttpServletResponse send(String method, String path, String body, boolean overMcp) throws Exception {
    var builder = request(HttpMethod.valueOf(method), path)
        .header("Host", "localhost").header("Authorization", "Bearer " + token);
    if (body != null) builder.contentType(MediaType.APPLICATION_JSON).content(body);
    // what ApiGateway sets on every call an agent makes, and gives it no way to leave out
    if (overMcp) builder.header(RedactedOverMcp.HEADER, "1");
    return mvc.perform(builder).andReturn().getResponse();
  }

  @Test
  void overMcpEveryOneOfThemIsRefusedUntilTheOperatorSaysOtherwise() throws Exception {
    for (String[] call : new String[][] {
        {"POST", CONTAINER + "/exec", EXEC},
        {"PUT", CONTAINER + "/files/content", WRITE},
        {"POST", CONTAINER + "/files/move", "{\"from\":\"a\",\"to\":\"b\"}"},
        {"DELETE", CONTAINER + "/files?path=a", null}}) {
      MockHttpServletResponse response = send(call[0], call[1], call[2], true);
      assertEquals(403, response.getStatus(), call[1]);
      assertTrue(response.getContentAsString().contains("MC_MCP_EXEC"), response.getContentAsString());
      assertEquals("403", log.recent(1).getFirst().outcome());
      assertEquals("mcp", log.recent(1).getFirst().via());
    }
    verifyNoInteractions(exec, files);
  }

  @Test
  void theDashboardIsNotHeldToIt() throws Exception {
    assertEquals(200, send("POST", CONTAINER + "/exec",
        "{\"command\":[\"true\"],\"cwd\":\"/data/workspace\",\"timeoutSeconds\":5}", false).getStatus());
    verify(exec).capture(HOST, "c1", "node", List.of("true"), "/data/workspace", null, Duration.ofSeconds(5));

    MockHttpServletResponse response = send("POST", CONTAINER + "/exec", EXEC, false);

    assertEquals(200, response.getStatus(), response.getContentAsString());
    assertEquals("out", new ObjectMapper().readTree(response.getContentAsString()).path("stdout").asText());
    verify(exec).capture(HOST, "c1", "node", List.of("sh", "-c", "echo hunter2"), null,
        "hunter3".getBytes(), Duration.ofSeconds(60));
  }

  @Test
  void theFilesRoutesPassOnWhatTheyAreAsked() throws Exception {
    when(files.read(any(), any(), any(), anyLong(), anyInt())).thenThrow(new NoSuchElementException("no such file"));
    assertEquals(200, send("GET", CONTAINER + "/files", null, true).getStatus());
    verify(files).list(HOST, "c1", "");
    assertEquals(404, send("GET", CONTAINER + "/files/content?path=a&offset=5&limit=10", null, true).getStatus());
    verify(files).read(HOST, "c1", "a", 5, 10);
    for (String bad : List.of("offset=-1", "limit=0", "limit=1048577")) {
      assertEquals(400, send("GET", CONTAINER + "/files/content?path=a&" + bad, null, false).getStatus(), bad);
    }

    assertEquals(200, send("PUT", CONTAINER + "/files/content",
        "{\"path\":\"a\",\"content\":\"AP8\\nQ\",\"encoding\":\"base64\",\"mode\":\"0600\",\"ifSha256\":\""
            + "a".repeat(64) + "\"}", false).getStatus());
    verify(files).write(HOST, "c1", "a", new byte[] {0, (byte) 0xff, 0x10}, "0600", "a".repeat(64));
    assertEquals(400, send("PUT", CONTAINER + "/files/content",
        "{\"path\":\"a\",\"content\":\"A*8Q\",\"encoding\":\"base64\"}", false).getStatus(), "not base64");
    assertEquals(413, send("PUT", CONTAINER + "/files/content",
        "{\"path\":\"a\",\"content\":\"" + "x".repeat(AgentFiles.MAX_WRITE_BYTES + 1) + "\"}", false).getStatus());

    assertEquals(200, send("POST", CONTAINER + "/files/move",
        "{\"from\":\"a\",\"to\":\"b\",\"overwrite\":true}", false).getStatus());
    verify(files).move(HOST, "c1", "a", "b", true);
    assertEquals("a → b", log.recent(1).getFirst().detail());
    assertEquals(204, send("DELETE", CONTAINER + "/files?path=b", null, false).getStatus());
    verify(files).delete(HOST, "c1", "b", false);
    assertEquals("b", log.recent(1).getFirst().detail());
  }

  @Test
  void theAuditLogNamesTheProgramAndTheFileAndQuotesNeither() throws Exception {
    send("POST", CONTAINER + "/exec", EXEC, false);
    send("PUT", CONTAINER + "/files/content", WRITE, false);

    MockHttpServletResponse listed = mvc.perform(get("/api/audit?limit=2").header("Host", "localhost")
        .header("Authorization", "Bearer " + token)).andReturn().getResponse();
    JsonNode entries = new ObjectMapper().readTree(listed.getContentAsString());
    assertEquals("PUT /api/containers/{hostId}/{id}/files/content", entries.get(0).path("route").asText());
    assertEquals("board/a.md", entries.get(0).path("detail").asText());
    assertEquals("sh", entries.get(1).path("detail").asText());
    assertEquals("dh-test/c1", entries.get(1).path("target").asText());
    assertEquals("200", entries.get(1).path("outcome").asText());
    assertFalse(listed.getContentAsString().contains("hunter"), listed.getContentAsString());
  }

  @Test
  void aCommandNobodyMayRunIsNotRun() throws Exception {
    for (String body : List.of("{}", "{\"command\":[]}", "{\"command\":[\" \"]}", "{\"command\":[null]}",
        "{\"command\":[\"true\"],\"timeoutSeconds\":0}", "{\"command\":[\"true\"],\"timeoutSeconds\":541}")) {
      assertEquals(400, send("POST", CONTAINER + "/exec", body, false).getStatus(), body);
    }
    for (String root : List.of("root", "0", "0:0", "root:node", "")) {
      AgentFramework framework = mock(AgentFramework.class);
      when(framework.runtime()).thenReturn(
          new RuntimeSpec("acme/agent", "/data", root, List.of("run"), List.of(), null, List.of()));
      when(frameworks.require(HOST, "c1")).thenReturn(framework);
      assertEquals(409, send("POST", CONTAINER + "/exec", EXEC, false).getStatus(), "as '" + root + "'");
    }
    verifyNoInteractions(exec);
  }

  @Test
  void aFileTooLargeOrBadlyDescribedIsNotWritten() throws Exception {
    assertEquals(413, send("PUT", CONTAINER + "/files/content",
        "{\"path\":\"a\",\"content\":\"" + "x".repeat(2 * 1024 * 1024 + 1) + "\"}", false).getStatus());
    for (String field : List.of("\"mode\":\"4755\"", "\"mode\":\"rwx\"", "\"encoding\":\"gzip\"",
        "\"ifSha256\":\"abc\"", "\"encoding\":\"base64\",\"content\":\"a\"")) {
      assertEquals(400, send("PUT", CONTAINER + "/files/content",
          "{\"path\":\"a\",\"content\":\"x\"," + field + "}", false).getStatus(), field);
    }
    verifyNoInteractions(files);
  }

  @Test
  void switchedOnAnAgentMayToo() {
    MockHttpServletRequest overMcp = new MockHttpServletRequest();
    overMcp.addHeader(RedactedOverMcp.HEADER, "1");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(overMcp));
    try {
      assertThrows(RefusedException.class, () -> new McpExecSwitch(false).require("running a command"));
      new McpExecSwitch(true).require("running a command");
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }
}
