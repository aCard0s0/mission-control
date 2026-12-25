package missioncontrol.agents.web;

import static missioncontrol.agents.web.AgentWebFixture.BASE;
import static missioncontrol.agents.web.AgentWebFixture.CONTAINER;
import static missioncontrol.agents.web.AgentWebFixture.HOST;
import static missioncontrol.agents.web.AgentWebFixture.PROFILE;
import static missioncontrol.agents.web.AgentWebFixture.hostIsConnected;
import static missioncontrol.agents.web.AgentWebFixture.hostIsDown;
import static missioncontrol.agents.web.AgentWebFixture.profile;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import missioncontrol.agents.AgentLifecycle;
import missioncontrol.agents.AgentMcpCatalogService;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.agents.api.ConnectCatalogMcpRequest;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.audit.McpExecSwitch;
import missioncontrol.credentials.CredentialService;
import missioncontrol.errors.ApiExceptionHandler;
import missioncontrol.hosts.HostService;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * An agent's MCP endpoints. The rule that carries the weight here is that a catalog-linked
 * entry may only change by syncing, so the write paths assert the target is custom first —
 * and that every one of them refuses a disconnected host before anything is written.
 *
 * <p>What a removal then does on both sides of the container/SQLite split is
 * {@code AgentLifecycleTest}'s.
 */
class AgentMcpControllerTest {

  private static final String MCP = BASE + "/mcp";
  private static final String SERVER = "files";
  private static final String BODY = """
      {"name":"files","transport":"stdio","command":"npx","args":"-y @example/files",
       "enabled":true,"environment":{"ROOT":"/data"}}
      """;

  private AgentProfiles profiles;
  private HostService hosts;
  private AgentMcpCatalogService mcpCatalog;
  private AgentLifecycle lifecycle;
  private CredentialService credentials;
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    profiles = mock(AgentProfiles.class);
    hosts = mock(HostService.class);
    mcpCatalog = mock(AgentMcpCatalogService.class);
    lifecycle = mock(AgentLifecycle.class);
    credentials = mock(CredentialService.class);
    mvc = MockMvcBuilders
        .standaloneSetup(new AgentMcpController(
            profiles, mcpCatalog, lifecycle, hosts, credentials, new McpExecSwitch(false)))
        .setControllerAdvice(new ApiExceptionHandler())
        .build();
  }

  @Test
  void addingAServerAssertsItIsCustomBeforeTheProfileIsWritten() throws Exception {
    hostIsConnected(hosts);
    when(profiles.addMcpServer(any(), anyString(), anyString(), any())).thenReturn(profile(PROFILE));

    mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value(PROFILE));

    InOrder order = inOrder(mcpCatalog, profiles);
    order.verify(mcpCatalog).assertCustom(HOST, CONTAINER, PROFILE, SERVER);
    order.verify(profiles).addMcpServer(eq(HOST), eq(CONTAINER), eq(PROFILE), any(McpServerDefinition.class));
  }

  @Test
  void aCatalogLinkedServerCannotBeOverwrittenThroughTheCustomWritePath() throws Exception {
    hostIsConnected(hosts);
    doThrow(new IllegalArgumentException("this server is linked to the catalog; sync it instead"))
        .when(mcpCatalog).assertCustom(HOST, CONTAINER, PROFILE, SERVER);

    mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON).content(BODY))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("this server is linked to the catalog; sync it instead"));

    verify(profiles, never()).addMcpServer(any(), anyString(), anyString(), any());
  }

  @Test
  void addingAServerRequiresANameAndATransport() throws Exception {
    mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"\",\"transport\":\"\"}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(profiles);
    verifyNoInteractions(lifecycle);
    verifyNoInteractions(hosts);
  }

  private McpServerDefinition saved(String body) throws Exception {
    hostIsConnected(hosts);
    when(credentials.valueFor("cred-1", "GITHUB_TOKEN")).thenReturn("tok-0123456789");
    when(profiles.addMcpServer(any(), anyString(), anyString(), any())).thenReturn(profile(PROFILE));
    ArgumentCaptor<McpServerDefinition> written = ArgumentCaptor.forClass(McpServerDefinition.class);
    mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk())
        .andExpect(content().string(not(containsString("tok-0123456789"))));
    verify(profiles).addMcpServer(eq(HOST), eq(CONTAINER), eq(PROFILE), written.capture());
    return written.getValue();
  }

  @Test
  void aHeaderIsFilledFromASavedCredentialUnderANameOfItsOwn() throws Exception {
    McpServerDefinition written = saved("""
        {"name":"files","transport":"http","url":"https://files.example/mcp",
         "headers":{"X-Team":"ops"},
         "credentials":[{"name":"Authorization","credentialId":"cred-1","key":"GITHUB_TOKEN",
                         "prefix":"Bearer "}]}
        """);

    assertEquals(Map.of("Authorization", "Bearer tok-0123456789", "X-Team", "ops"), written.headers());
  }

  @Test
  void aStdioServerGetsItAsAnEnvironmentVariable() throws Exception {
    McpServerDefinition written = saved("""
        {"name":"files","transport":"stdio","command":"npx",
         "credentials":[{"name":"API_TOKEN","credentialId":"cred-1","key":"GITHUB_TOKEN"}]}
        """);

    assertEquals(Map.of("API_TOKEN", "tok-0123456789"), written.environment());
  }

  @Test
  void aCredentialReferenceThatCannotBeUsedWritesNothing() throws Exception {
    hostIsConnected(hosts);
    when(credentials.valueFor("cred-1", "GITHUB_TOKEN")).thenReturn("tok-0123456789");
    when(credentials.valueFor("ghost", "GITHUB_TOKEN")).thenThrow(new NoSuchElementException("no such credential"));
    String http = "{\"name\":\"files\",\"transport\":\"http\",\"url\":\"https://f.example\",%s}";
    String ref = "{\"name\":\"Authorization\",\"credentialId\":\"%s\",\"key\":\"GITHUB_TOKEN\"}";

    // a header name is not case sensitive, so this is the same one twice
    mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON).content(http.formatted(
            "\"headers\":{\"authorization\":\"x\"},\"credentials\":[" + ref.formatted("cred-1") + "]")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("Authorization is given more than once"));
    mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON).content(http.formatted(
            "\"credentials\":[" + ref.formatted("ghost") + "]")))
        .andExpect(status().isNotFound());
    mvc.perform(post(MCP).contentType(MediaType.APPLICATION_JSON).content(http.formatted(
            "\"credentials\":[{\"name\":\"Authorization\",\"credentialId\":\"cred-1\"}]")))
        .andExpect(status().isBadRequest());
    // left out of an update, headers mean "keep them", which a new one would quietly undo
    mvc.perform(put(MCP + "/" + SERVER).contentType(MediaType.APPLICATION_JSON).content(http.formatted(
            "\"credentials\":[" + ref.formatted("cred-1") + "]")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value(containsString("send `headers` along")));

    verifyNoInteractions(profiles);
  }

  @Test
  void updatingChecksThePathNameNotTheBodyNameSoARenameStaysAtomic() throws Exception {
    hostIsConnected(hosts);
    when(profiles.updateMcpServer(any(), anyString(), anyString(), anyString(), any()))
        .thenReturn(profile(PROFILE));

    mvc.perform(put(MCP + "/" + SERVER).contentType(MediaType.APPLICATION_JSON).content("""
            {"name":"files-v2","transport":"stdio","command":"npx","args":"-y @example/files"}
            """))
        .andExpect(status().isOk());

    // the entry being replaced is the one named in the path; the body name is its new name
    verify(mcpCatalog).assertCustom(HOST, CONTAINER, PROFILE, SERVER);
    verify(profiles).updateMcpServer(eq(HOST), eq(CONTAINER), eq(PROFILE), eq(SERVER), any());
  }

  @Test
  void togglingAServerRequiresAnExplicitBooleanSoAMissingFieldIsNotReadAsFalse() throws Exception {
    mvc.perform(put(MCP + "/" + SERVER + "/enabled")
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(profiles);
    verifyNoInteractions(lifecycle);
  }

  @Test
  void togglingAServerWritesTheFlag() throws Exception {
    hostIsConnected(hosts);
    when(profiles.setMcpServerEnabled(HOST, CONTAINER, PROFILE, SERVER, false)).thenReturn(profile(PROFILE));

    mvc.perform(put(MCP + "/" + SERVER + "/enabled")
            .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
        .andExpect(status().isOk());

    verify(profiles).setMcpServerEnabled(HOST, CONTAINER, PROFILE, SERVER, false);
  }

  @Test
  void removingAServerHandsTheResolvedHostToTheLifecycle() throws Exception {
    // the profile write and the link drop, and the order between them, are AgentLifecycleTest's
    hostIsConnected(hosts);
    when(lifecycle.removeMcpServer(HOST, CONTAINER, PROFILE, SERVER)).thenReturn(profile(PROFILE));

    mvc.perform(delete(MCP + "/" + SERVER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value(PROFILE));

    verify(lifecycle).removeMcpServer(HOST, CONTAINER, PROFILE, SERVER);
  }

  @Test
  void connectingToTheCatalogRequiresBothAServerIdAndAnAlias() throws Exception {
    mvc.perform(post(MCP + "/catalog")
            .contentType(MediaType.APPLICATION_JSON).content("{\"serverId\":\"srv-1\",\"alias\":\"\"}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(hosts);
  }

  @Test
  void theCatalogEndpointsCheckTheHostThenDelegateToTheCatalogService() throws Exception {
    hostIsConnected(hosts);
    when(mcpCatalog.connect(eq(HOST), eq(CONTAINER), eq(PROFILE), any(ConnectCatalogMcpRequest.class)))
        .thenReturn(profile(PROFILE));
    when(mcpCatalog.sync(HOST, CONTAINER, PROFILE, SERVER)).thenReturn(profile(PROFILE));
    when(mcpCatalog.unlink(HOST, CONTAINER, PROFILE, SERVER)).thenReturn(profile(PROFILE));

    mvc.perform(post(MCP + "/catalog").contentType(MediaType.APPLICATION_JSON)
            .content("{\"serverId\":\"srv-1\",\"alias\":\"files\"}"))
        .andExpect(status().isOk());
    mvc.perform(post(MCP + "/" + SERVER + "/sync")).andExpect(status().isOk());
    mvc.perform(delete(MCP + "/" + SERVER + "/link")).andExpect(status().isOk());

    verify(mcpCatalog).sync(HOST, CONTAINER, PROFILE, SERVER);
    verify(mcpCatalog).unlink(HOST, CONTAINER, PROFILE, SERVER);
    // the controller resolves the host once and hands the ref down, so nothing downstream
    // has a reason to resolve it a second time
    verify(hosts, never()).ref(anyString());
  }

  @Test
  void testingAServerReportsTheProbeResult() throws Exception {
    hostIsConnected(hosts);
    when(profiles.testMcpServer(HOST, CONTAINER, PROFILE, SERVER))
        .thenReturn(new McpTestResult(
            SERVER, "ok", 2, List.of("read", "write"), 42L, null, 1_700_000_000_000L));

    mvc.perform(post(MCP + "/" + SERVER + "/test"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ok"))
        .andExpect(jsonPath("$.tools").value(2))
        .andExpect(jsonPath("$.toolNames[1]").value("write"));
  }

  @Test
  void aDisconnectedHostFailsEveryMcpEndpointBeforeAnythingIsWritten() throws Exception {
    hostIsDown(hosts);

    for (RequestBuilder request : List.of(
        post(MCP).contentType(MediaType.APPLICATION_JSON).content(BODY),
        put(MCP + "/" + SERVER).contentType(MediaType.APPLICATION_JSON).content(BODY),
        put(MCP + "/" + SERVER + "/enabled")
            .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"),
        delete(MCP + "/" + SERVER),
        post(MCP + "/catalog").contentType(MediaType.APPLICATION_JSON)
            .content("{\"serverId\":\"srv-1\",\"alias\":\"files\"}"),
        post(MCP + "/" + SERVER + "/sync"),
        delete(MCP + "/" + SERVER + "/link"),
        post(MCP + "/" + SERVER + "/test"))) {
      mvc.perform(request).andExpect(status().isServiceUnavailable());
    }

    verifyNoInteractions(profiles);
    verifyNoInteractions(lifecycle);
    verify(mcpCatalog, never()).connect(any(), anyString(), anyString(), any());
    verify(mcpCatalog, never()).sync(any(), anyString(), anyString(), anyString());
    verify(mcpCatalog, never()).unlink(any(), anyString(), anyString(), anyString());
  }
}
