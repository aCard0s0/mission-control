package missioncontrol.mcpendpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import missioncontrol.agents.RoutedFiles;
import missioncontrol.docker.DockerExecService;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.hosts.HostService;
import missioncontrol.support.FakeRuns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * {@code POST /mcp} end to end: the real application on a real port, driven by the official MCP
 * Java SDK client — an implementation of the protocol that is not ours, so a pass here means
 * an off-the-shelf agent can connect — plus raw HTTP for what a client library hides (status
 * codes, headers, statelessness).
 *
 * <p>The nested classes boot their own contexts in {@code read} and {@code off} mode; the outer
 * one runs the default, {@code full}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureMockMvc
class McpServerE2ETest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  @Value("${mc.auth-token}")
  private String token;

  @LocalServerPort
  private int port;

  @Autowired
  private MockMvc mvc;

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping mappings;

  private McpSyncClient client;

  @BeforeEach
  void connect() {
    client = sdkClient(port, token);
  }

  @AfterEach
  void disconnect() {
    client.closeGracefully();
  }

  // ── an independent client speaks the protocol with us ───────────────────

  @Test
  void theSdkClientInitializesAndMeetsMissionControl() {
    // a handshake the SDK rejects (wrong version, bad envelope, an SSE it cannot parse) means
    // no stock MCP client can connect at all
    McpSchema.InitializeResult init = client.initialize();

    assertEquals("mission-control", init.serverInfo().name());
    assertTrue(McpEndpointController.PROTOCOL_VERSIONS.contains(init.protocolVersion()),
        init.protocolVersion());
  }

  @Test
  void theSdkClientListsExactlyTheTwoGatewayTools() {
    client.initialize();

    List<String> names = client.listTools().tools().stream().map(McpSchema.Tool::name).toList();

    // a third tool, or a renamed one, is a contract change every configured agent notices
    assertEquals(List.of("api_reference", "api_call"), names);
  }

  @Test
  void apiReferenceFindsTheRouteInTheBundledDocs() {
    client.initialize();

    McpSchema.CallToolResult result = client.callTool(
        new McpSchema.CallToolRequest("api_reference", Map.of("query", "prompts")));

    // without the reference an agent has to guess paths and bodies
    assertFalse(Boolean.TRUE.equals(result.isError()), text(result));
    assertTrue(text(result).contains("/api/prompts"), text(result));
  }

  @Test
  void apiCallRoundTripsThroughTheControllerAndTheDatabase() throws Exception {
    client.initialize();
    String title = "mcp-e2e-" + System.nanoTime();

    // POST → the gateway → loopback → PromptController → SQLite. A break anywhere in that chain
    // (token not forwarded, body not sent as JSON, wrong port) fails here.
    McpSchema.CallToolResult created = apiCall(Map.of("method", "POST", "path", "/api/prompts",
        "body", Map.of("title", title, "body", "written by an agent")));
    assertFalse(Boolean.TRUE.equals(created.isError()), text(created));
    assertTrue(text(created).startsWith("HTTP 2"), text(created));
    String id = JSON.readTree(bodyOf(created)).path("id").asText();
    assertFalse(id.isBlank(), text(created));

    McpSchema.CallToolResult listed = apiCall(Map.of("method", "GET", "path", "/api/prompts"));
    assertTrue(text(listed).startsWith("HTTP 200"), text(listed));
    assertTrue(bodyOf(listed).contains(title), "the created prompt is not listed: " + text(listed));

    McpSchema.CallToolResult deleted = apiCall(Map.of("method", "DELETE", "path", "/api/prompts/" + id));
    assertFalse(Boolean.TRUE.equals(deleted.isError()), text(deleted));
    assertFalse(bodyOf(apiCall(Map.of("method", "GET", "path", "/api/prompts"))).contains(title),
        "the prompt survived its DELETE");
  }

  @Test
  void aKeySavedAsPlainTextIsNotHandedToAnAgent() throws Exception {
    client.initialize();
    String key = "sk-" + "x1".repeat(20);
    McpSchema.CallToolResult created = apiCall(Map.of("method", "POST", "path", "/api/credentials",
        "body", Map.of("name", "mcp-e2e-" + System.nanoTime(),
            "entries", List.of(Map.of("key", "OPENAI_API_KEY", "value", key, "secret", false)))));
    String id = JSON.readTree(bodyOf(created)).path("id").asText();
    try {
      // a stored flag saying "not a secret" once let a whole key out through this very call
      McpSchema.CallToolResult listed = apiCall(Map.of("method", "GET", "path", "/api/credentials"));
      assertTrue(bodyOf(listed).contains(id), text(listed));
      assertFalse(text(listed).contains(key) || text(created).contains(key), "the key was returned");
    } finally {
      apiCall(Map.of("method", "DELETE", "path", "/api/credentials/" + id));
    }
  }

  @Test
  void theRouteThatServesAWebhookSecretIsRefusedWhereverItIsMapped() {
    client.initialize();
    // the gateway refuses by path, so the path is taken from the handler: renaming the route
    // without touching the gateway would otherwise leave every test green and the secret served
    List<String> patterns = mappings.getHandlerMethods().entrySet().stream()
        .filter(e -> e.getValue().getBeanType().getSimpleName().equals("AgentWebhooksController")
            && e.getValue().getMethod().getName().equals("secret"))
        .flatMap(e -> e.getKey().getPatternValues().stream())
        .toList();
    assertEquals(1, patterns.size(), "the handler that returns the secret has moved: " + patterns);

    McpSchema.CallToolResult result = apiCall(Map.of("method", "GET",
        "path", patterns.getFirst().replaceAll("\\{[^}]+}", "x")));

    assertTrue(Boolean.TRUE.equals(result.isError()), text(result));
    // refused by the gateway, not answered by the controller with some status
    assertFalse(text(result).startsWith("HTTP "), text(result));
    assertTrue(text(result).contains("secret"), text(result));
  }

  @Test
  void anUnknownApiPathIsAnErrorResultCarrying404() {
    client.initialize();

    McpSchema.CallToolResult result = apiCall(Map.of("method", "GET", "path", "/api/nope"));

    // a 4xx that came back as a success would let an agent think the call worked
    assertTrue(Boolean.TRUE.equals(result.isError()), text(result));
    assertTrue(text(result).startsWith("HTTP 404"), text(result));
  }

  @Test
  void aPathOutsideTheApiIsRefusedAsAnErrorResult() {
    client.initialize();

    McpSchema.CallToolResult result = apiCall(Map.of("method", "GET", "path", "/health"));

    // the gateway is for /api/ only; anything else reaching loopback widens the surface
    assertTrue(Boolean.TRUE.equals(result.isError()), text(result));
    assertFalse(text(result).startsWith("HTTP "), "the refused path was actually called: " + text(result));
  }

  // ── raw HTTP: what a client library hides ───────────────────────────────

  @Test
  void noTokenOrTheWrongTokenIs401() throws Exception {
    // the endpoint drives the Docker host; an open one hands it to anyone on the network
    assertEquals(401, rpc(port, null, initialize()).statusCode());
    assertEquals(401, rpc(port, "wrong", initialize()).statusCode());
  }

  @Test
  void getAndDeleteAre405AndNeverTheShell() throws Exception {
    // the spec has a client open GET for a server stream and DELETE to end a session; a stateless
    // server answers 405 to both. The SPA fallback answering GET with 200 HTML would make a
    // client try to parse the Angular shell as an event stream.
    for (String method : List.of("GET", "DELETE")) {
      HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(mcpUri(port))
          .method(method, HttpRequest.BodyPublishers.noBody())
          .header("Authorization", "Bearer " + token)
          .header("Accept", "application/json, text/event-stream")
          .build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(405, response.statusCode(), method);
      assertFalse(response.body().contains("angular-shell-placeholder"), method + " served the shell");
    }
  }

  @Test
  void noResponseEverCarriesASessionId() throws Exception {
    // a session id obliges every later request to echo it, and a restart (or a second replica)
    // would then reject every agent mid-conversation
    for (String body : List.of(initialize(), toolsList(), "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}")) {
      HttpResponse<String> response = rpc(port, token, body);
      assertTrue(response.statusCode() < 300, response.statusCode() + " for " + body);
      assertTrue(response.headers().firstValue("Mcp-Session-Id").isEmpty(), "session id on " + body);
    }
  }

  @Test
  void toolsListWorksColdWithNoPriorInitialize() throws Exception {
    // stateless means any request can land on a fresh server; nothing may depend on a handshake
    // the server would have had to remember
    HttpClient fresh = HttpClient.newHttpClient();
    HttpResponse<String> response = fresh.send(rpcRequest(port, token, toolsList()),
        HttpResponse.BodyHandlers.ofString());

    assertEquals(200, response.statusCode(), response.body());
    assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
    JsonNode tools = JSON.readTree(response.body()).path("result").path("tools");
    assertEquals(2, tools.size(), response.body());
  }

  @Test
  void aHostOutsideTheAllowlistIs403() throws Exception {
    // DNS rebinding: a hostile page whose name resolves here must not reach /mcp. The JDK client
    // will not send a custom Host header, so MockMvc carries it, as in HttpSurfaceTest.
    int status = mvc.perform(post("http://evil.example/mcp")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content(toolsList()))
        .andReturn().getResponse().getStatus();

    assertEquals(403, status);
  }

  // ── mode=read ───────────────────────────────────────────────────────────

  @Nested
  @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
      properties = "mc.mcp.mode=read")
  @ActiveProfiles("test")
  class ReadMode {

    @Value("${mc.auth-token}")
    private String readToken;

    @LocalServerPort
    private int readPort;

    @Test
    void theToolListAdvertisesOnlyGet() throws Exception {
      // an agent shown POST in the schema keeps trying it and reading refusals
      JsonNode tools = JSON.readTree(rpc(readPort, readToken, toolsList()).body())
          .path("result").path("tools");
      JsonNode apiCall = tools.get(1);
      assertEquals("api_call", apiCall.path("name").asText());
      assertEquals("[\"GET\"]",
          apiCall.path("inputSchema").path("properties").path("method").path("enum").toString());
    }

    @Test
    void aPostIsRefusedAndAGetStillWorks() {
      McpSyncClient readClient = sdkClient(readPort, readToken);
      try {
        readClient.initialize();

        // the whole point of read mode: the token alone could write, the endpoint must not
        McpSchema.CallToolResult post = readClient.callTool(new McpSchema.CallToolRequest("api_call",
            Map.of("method", "POST", "path", "/api/prompts", "body", Map.of("title", "t", "body", "b"))));
        assertTrue(Boolean.TRUE.equals(post.isError()), text(post));
        assertTrue(text(post).contains("read-only"), text(post));
        for (Map.Entry<String, String> run : Map.of(
            "/api/containers/h/c/exec", "POST", "/api/containers/h/c/files/content", "PUT",
            "/api/containers/h/c/files", "DELETE", "/api/agents/h/c/a/runs", "POST",
            "/api/agents/h/c/a/run-settings", "PUT", "/api/schedules", "POST",
            "/api/schedules/s/run", "POST", "/api/schedules/s", "DELETE").entrySet()) {
          McpSchema.CallToolResult refused = readClient.callTool(new McpSchema.CallToolRequest("api_call",
              Map.of("method", run.getValue(), "path", run.getKey(), "body", Map.of())));
          assertTrue(text(refused).contains("read-only"), run + " → " + text(refused));
        }

        McpSchema.CallToolResult get = readClient.callTool(new McpSchema.CallToolRequest("api_call",
            Map.of("method", "GET", "path", "/api/prompts")));
        assertFalse(Boolean.TRUE.equals(get.isError()), text(get));
        assertTrue(text(get).startsWith("HTTP 200"), text(get));
      } finally {
        readClient.closeGracefully();
      }
    }

    @MockitoBean private HostService hosts;
    @MockitoBean private Frameworks frameworks;
    @MockitoBean private DockerExecService exec;
    @MockitoBean private RoutedFiles files;
    @Autowired private JdbcTemplate jdbc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping readMappings;

    /** How many rows every table has. */
    private Map<String, Long> rows() {
      Map<String, Long> counts = new TreeMap<>();
      for (String table : jdbc.queryForList(
          "SELECT name FROM sqlite_master WHERE type = 'table'", String.class)) {
        counts.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM \"" + table + "\"", Long.class));
      }
      return counts;
    }

    @Test
    void everyRouteThatChangesSomethingIsRefusedBeforeItIsReached() throws Exception {
      Map<String, Long> before = rows();
      clearInvocations(hosts, frameworks, exec, files);
      Set<String> refused = new TreeSet<>();
      for (RequestMappingInfo route : readMappings.getHandlerMethods().keySet()) {
        for (RequestMethod method : route.getMethodsCondition().getMethods()) {
          for (String pattern : route.getPatternValues()) {
            if (method == RequestMethod.GET || !pattern.startsWith("/api/")) continue;
            String path = pattern.replaceAll("\\{[^}]+}", "x");
            String answer = call(method.name(), path);
            assertTrue(answer.contains("MC_MCP_MODE=read"), method + " " + path + " → " + answer);
            refused.add(method + " " + pattern.replaceAll("\\{[^}]+}", "*"));
          }
        }
      }

      String container = "/api/containers/*/*", agent = "/api/agents/*/*/*";
      for (String named : List.of("POST " + container + "/exec", "PUT " + container + "/files/content",
          "POST " + container + "/files/move", "DELETE " + container + "/files",
          "POST " + agent + "/runs", "POST " + agent + "/runs/*/cancel", "PUT " + agent + "/run-settings",
          "POST /api/schedules", "POST /api/schedules/*/pause", "POST /api/schedules/*/resume",
          "POST /api/schedules/*/run", "POST /api/schedules/*/stop", "DELETE /api/schedules/*",
          "POST " + agent + "/cron", "PATCH " + agent + "/cron/*", "POST " + agent + "/cron/*/pause",
          "POST " + agent + "/cron/*/resume", "POST " + agent + "/cron/*/run", "DELETE " + agent + "/cron/*",
          "POST " + agent + "/mcp", "PUT " + agent + "/mcp/*", "PUT " + agent + "/mcp/*/enabled",
          "DELETE " + agent + "/mcp/*", "POST " + agent + "/mcp/catalog", "POST " + agent + "/mcp/*/sync",
          "DELETE " + agent + "/mcp/*/link")) {
        assertTrue(refused.contains(named), named + " is not among " + refused);
      }
      verifyNoInteractions(exec, files);
      verify(hosts, never()).requireConnected(any());
      assertEquals(before, rows());
    }

    @Test
    void whatOnlyLooksStillWorks() throws Exception {
      DockerHostRef host = new DockerHostRef("h", "unix:///sock");
      AgentFramework framework = mock(AgentFramework.class);
      AgentProfiles profiles = mock(AgentProfiles.class);
      when(framework.runs()).thenReturn(new FakeRuns("a"));
      when(framework.profiles()).thenReturn(profiles);
      when(hosts.requireConnected("h")).thenReturn(host);
      when(frameworks.of(any(DockerHostRef.class), any())).thenReturn(framework);
      when(frameworks.fullId(any(), any())).thenAnswer(call -> call.getArgument(1));

      for (String path : List.of("/api/containers/h/c/files", "/api/agents/h/c/a/runs",
          "/api/agents/h/c/a/run-settings", "/api/agents/h/c/a/cron", "/api/agents", "/api/schedules",
          "/api/audit")) {
        String answer = path.equals("/api/agents")
            ? call("GET", path, "{\"hostId\":\"h\",\"containerId\":\"c\"}") : call("GET", path);
        assertTrue(answer.startsWith("HTTP 200"), path + " → " + answer);
      }
    }

    private String call(String method, String path) throws Exception {
      return call(method, path, "{}");
    }

    private String call(String method, String path, String query) throws Exception {
      return JSON.readTree(rpc(readPort, readToken, """
          {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"api_call",
           "arguments":{"method":"%s","path":"%s","query":%s}}}""".formatted(method, path, query)).body())
          .at("/result/content/0/text").asText();
    }
  }

  // ── mode=off ────────────────────────────────────────────────────────────

  @Nested
  @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
      properties = "mc.mcp.mode=off")
  @ActiveProfiles("test")
  class OffMode {

    @Value("${mc.auth-token}")
    private String offToken;

    @LocalServerPort
    private int offPort;

    @Test
    void theEndpointIsAbsentNotRefusingAndNotTheShell() throws Exception {
      // off must look like no endpoint at all; a GET answered with the Angular shell would tell a
      // client something is there
      HttpResponse<String> postResponse = rpc(offPort, offToken, initialize());
      assertEquals(404, postResponse.statusCode(), postResponse.body());

      HttpResponse<String> getResponse = HTTP.send(HttpRequest.newBuilder(mcpUri(offPort))
          .header("Authorization", "Bearer " + offToken).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(404, getResponse.statusCode(), getResponse.body());
      assertFalse(getResponse.body().contains("angular-shell-placeholder"), "GET /mcp served the shell");
    }
  }

  // ── fixtures ────────────────────────────────────────────────────────────

  private McpSchema.CallToolResult apiCall(Map<String, Object> arguments) {
    return client.callTool(new McpSchema.CallToolRequest("api_call", arguments));
  }

  private static McpSyncClient sdkClient(int port, String token) {
    HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport
        .builder("http://localhost:" + port)
        .endpoint("/mcp")
        .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + token))
        .build();
    return McpClient.sync(transport).requestTimeout(Duration.ofSeconds(30)).build();
  }

  private static String text(McpSchema.CallToolResult result) {
    assertEquals(1, result.content().size(), String.valueOf(result));
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  /** The response body after api_call's {@code HTTP <status>\n\n} preamble. */
  private static String bodyOf(McpSchema.CallToolResult result) {
    String text = text(result);
    int blank = text.indexOf("\n\n");
    assertTrue(blank > 0, text);
    return text.substring(blank + 2);
  }

  private static URI mcpUri(int port) {
    return URI.create("http://localhost:" + port + "/mcp");
  }

  private static HttpRequest rpcRequest(int port, String token, String body) {
    HttpRequest.Builder request = HttpRequest.newBuilder(mcpUri(port))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(body));
    if (token != null) request.header("Authorization", "Bearer " + token);
    return request.build();
  }

  private static HttpResponse<String> rpc(int port, String token, String body) throws Exception {
    return HTTP.send(rpcRequest(port, token, body), HttpResponse.BodyHandlers.ofString());
  }

  private static String initialize() {
    return """
        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",
         "capabilities":{},"clientInfo":{"name":"e2e","version":"0"}}}""";
  }

  private static String toolsList() {
    return "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
  }
}
