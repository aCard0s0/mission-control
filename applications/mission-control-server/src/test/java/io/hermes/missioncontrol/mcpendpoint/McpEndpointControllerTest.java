package io.hermes.missioncontrol.mcpendpoint;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * The JSON-RPC protocol of {@code POST /mcp}, driven without Spring. The gateway is a recording
 * subclass: its own behaviour is {@link ApiGatewayTest}'s, here only what the controller hands it.
 */
class McpEndpointControllerTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String DOC = "# API\n\nintro\n\n## Access\n\nBearer.\n\n## Containers\n\nGET /api/containers\n";

  private final List<JsonNode> gatewayCalls = new ArrayList<>();
  private final List<String> gatewayAuth = new ArrayList<>();
  private ApiGateway.Result gatewayAnswer = new ApiGateway.Result("HTTP 200\n\n{}", false);

  private McpEndpointController controller(McpMode mode) {
    ApiGateway gateway = new ApiGateway(mode, () -> 1) {
      @Override
      public Result call(JsonNode arguments, String authorization) {
        gatewayCalls.add(arguments);
        gatewayAuth.add(authorization);
        return gatewayAnswer;
      }
    };
    return new McpEndpointController(JSON, mode, "9.9.9", gateway,
        new ApiReference(DOC, () -> List.of("GET /api/containers")));
  }

  private ResponseEntity<JsonNode> post(String body) {
    return controller(McpMode.FULL).handle(body, null);
  }

  private static String request(String method, String params) {
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\""
        + (params == null ? "" : ",\"params\":" + params) + "}";
  }

  private JsonNode ok(String method, String params) {
    ResponseEntity<JsonNode> response = post(request(method, params));
    assertEquals(HttpStatus.OK, response.getStatusCode());
    return response.getBody();
  }

  private static void assertRpcError(ResponseEntity<JsonNode> response, HttpStatus status, int code) {
    assertEquals(status, response.getStatusCode());
    assertEquals(code, response.getBody().at("/error/code").asInt());
    assertFalse(response.getBody().has("result"));
  }

  // ---- rejections ----------------------------------------------------------------------

  @Test
  void anEmptyOrBlankBodyIsAParseErrorWith400() {
    for (String body : new String[] {null, "", "   \n"}) {
      ResponseEntity<JsonNode> response = post(body);

      assertRpcError(response, HttpStatus.BAD_REQUEST, -32700);
      assertTrue(response.getBody().get("id").isNull());
    }
  }

  @Test
  void invalidJsonIsAParseErrorWith400() {
    for (String body : new String[] {"{", "not json", "{\"method\":", "{'a':1}"}) {
      assertRpcError(post(body), HttpStatus.BAD_REQUEST, -32700);
    }
  }

  @Test
  void anythingButOneRequestObjectWithAStringMethodIsAnInvalidRequest() {
    // a batch included: MCP dropped batching and answering half of one is worse than refusing it
    for (String body : new String[] {
        "{}", "null", "[]", "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]", "5", "\"ping\"", "true",
        "{\"id\":1}", "{\"id\":1,\"method\":5}", "{\"id\":1,\"method\":null}", "{\"id\":1,\"method\":[\"ping\"]}",
        "{\"id\":1,\"method\":{}}"}) {
      ResponseEntity<JsonNode> response = post(body);

      assertRpcError(response, HttpStatus.BAD_REQUEST, -32600);
      assertTrue(response.getBody().get("id").isNull(), body);
    }
  }

  @Test
  void anIdThatIsNotAStringOrANumberIsAnInvalidRequest() {
    for (String id : new String[] {"null", "true", "[1]", "{}"}) {
      ResponseEntity<JsonNode> response = post("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"ping\"}");

      assertRpcError(response, HttpStatus.BAD_REQUEST, -32600);
    }
  }

  @Test
  void anUnknownMethodIsMethodNotFoundWithTheIdEchoed() {
    ResponseEntity<JsonNode> response = post("{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"method\":\"resources/list\"}");

    // a JSON-RPC error rides a 200: the transport worked, the method did not exist
    assertRpcError(response, HttpStatus.OK, -32601);
    assertEquals("abc", response.getBody().get("id").asText());
    assertEquals("method not found: resources/list", response.getBody().at("/error/message").asText());
  }

  @Test
  void anUnknownToolIsInvalidParams() {
    JsonNode out = ok("tools/call", "{\"name\":\"shell\",\"arguments\":{}}");

    assertEquals(-32602, out.at("/error/code").asInt());
    assertTrue(out.at("/error/message").asText().contains("unknown tool: shell"));
    assertTrue(gatewayCalls.isEmpty());
  }

  @Test
  void aMissingToolNameIsInvalidParams() {
    assertEquals(-32602, ok("tools/call", "{}").at("/error/code").asInt());
    assertEquals(-32602, ok("tools/call", null).at("/error/code").asInt());
  }

  @Test
  void argumentsThatAreNotAnObjectAreInvalidParamsAndNothingRuns() {
    for (String arguments : new String[] {"\"x\"", "[]", "5", "true"}) {
      JsonNode out = ok("tools/call", "{\"name\":\"api_call\",\"arguments\":" + arguments + "}");

      assertEquals(-32602, out.at("/error/code").asInt(), arguments);
      assertEquals("arguments must be an object", out.at("/error/message").asText());
    }
    assertTrue(gatewayCalls.isEmpty());
  }

  // ---- protocol ------------------------------------------------------------------------

  @Test
  void aSupportedProtocolVersionIsEchoedBack() {
    for (String version : McpEndpointController.PROTOCOL_VERSIONS) {
      JsonNode out = ok("initialize", "{\"protocolVersion\":\"" + version + "\"}");

      assertEquals(version, out.at("/result/protocolVersion").asText());
    }
  }

  @Test
  void anUnsupportedOrMissingProtocolVersionIsAnsweredWithTheNewest() {
    for (String params : new String[] {
        "{\"protocolVersion\":\"1999-01-01\"}", "{\"protocolVersion\":5}", "{}", null}) {
      assertEquals("2025-06-18", ok("initialize", params).at("/result/protocolVersion").asText(), params);
    }
  }

  @Test
  void initializeAdvertisesToolsAndTheServerVersion() {
    JsonNode result = ok("initialize", "{\"protocolVersion\":\"2025-06-18\"}").get("result");

    assertTrue(result.at("/capabilities/tools").isObject());
    assertEquals("mission-control", result.at("/serverInfo/name").asText());
    assertEquals("9.9.9", result.at("/serverInfo/version").asText());
    assertTrue(result.get("instructions").asText().contains("api_reference"));
  }

  @Test
  void theResponseEnvelopeIsJsonRpcTwoWithTheRequestsId() {
    JsonNode numeric = ok("ping", null);
    JsonNode text = post("{\"jsonrpc\":\"2.0\",\"id\":\"req-7\",\"method\":\"ping\"}").getBody();

    assertEquals("2.0", numeric.get("jsonrpc").asText());
    assertEquals(1, numeric.get("id").asInt());
    assertTrue(numeric.get("result").isObject());
    assertEquals(0, numeric.get("result").size());
    assertEquals("req-7", text.get("id").asText());
  }

  @Test
  void aNotificationIsAcceptedWithNoBody() {
    for (String method : new String[] {"notifications/initialized", "notifications/cancelled", "ping", "bogus"}) {
      ResponseEntity<JsonNode> response = post("{\"jsonrpc\":\"2.0\",\"method\":\"" + method + "\"}");

      assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), method);
      assertNull(response.getBody(), method);
    }
  }

  @Test
  void toolsListNeedsNoPriorInitialize() {
    // stateless: any request stands alone, so a restart or another replica loses nothing
    assertEquals(2, ok("tools/list", null).at("/result/tools").size());
  }

  @Test
  void fullModeListsBothToolsWithTheirSchemas() {
    JsonNode tools = ok("tools/list", null).at("/result/tools");
    JsonNode reference = tools.get(0);
    JsonNode call = tools.get(1);

    assertEquals("api_reference", reference.get("name").asText());
    assertEquals("object", reference.at("/inputSchema/type").asText());
    assertEquals("string", reference.at("/inputSchema/properties/query/type").asText());
    assertFalse(reference.at("/inputSchema").has("required"), "query is optional");
    assertTrue(reference.at("/annotations/readOnlyHint").asBoolean());

    assertEquals("api_call", call.get("name").asText());
    assertEquals(List.of("method", "path"), strings(call.at("/inputSchema/required")));
    assertEquals(List.of("GET", "POST", "PUT", "PATCH", "DELETE"),
        strings(call.at("/inputSchema/properties/method/enum")));
    assertEquals("string", call.at("/inputSchema/properties/path/type").asText());
    assertEquals("object", call.at("/inputSchema/properties/query/type").asText());
    assertTrue(call.at("/inputSchema/properties").has("body"));
    assertTrue(call.at("/annotations/destructiveHint").asBoolean());
    assertFalse(call.at("/annotations").has("readOnlyHint"));
    assertTrue(call.get("description").asText().contains("no undo"));
  }

  @Test
  void readModeOffersOnlyGetAndMarksTheCallReadOnly() {
    JsonNode out = JsonNodeOf(controller(McpMode.READ).handle(request("tools/list", null), null));
    JsonNode call = out.at("/result/tools/1");

    assertEquals(List.of("GET"), strings(call.at("/inputSchema/properties/method/enum")));
    assertTrue(call.at("/annotations/readOnlyHint").asBoolean());
    assertFalse(call.at("/annotations").has("destructiveHint"));
    assertTrue(call.get("description").asText().contains("read-only mode"));
    assertFalse(call.get("description").asText().contains("no undo"));
  }

  private static JsonNode JsonNodeOf(ResponseEntity<JsonNode> response) {
    return response.getBody();
  }

  private static List<String> strings(JsonNode array) {
    List<String> out = new ArrayList<>();
    array.forEach(node -> out.add(node.asText()));
    return out;
  }

  // ---- tools/call ----------------------------------------------------------------------

  @Test
  void apiReferenceAnswersFromTheReferenceAsTextContent() {
    JsonNode result = ok("tools/call", "{\"name\":\"api_reference\",\"arguments\":{\"query\":\"containers\"}}")
        .get("result");

    assertFalse(result.get("isError").asBoolean());
    assertEquals("text", result.at("/content/0/type").asText());
    assertTrue(result.at("/content/0/text").asText().contains("## Containers"));
    assertTrue(gatewayCalls.isEmpty(), "the reference never touches the gateway");
  }

  @Test
  void apiReferenceWithoutAStringQueryGivesTheOverview() {
    for (String arguments : new String[] {"{}", "{\"query\":5}", "{\"query\":null}", "null"}) {
      String text = ok("tools/call", "{\"name\":\"api_reference\",\"arguments\":" + arguments + "}")
          .at("/result/content/0/text").asText();

      assertTrue(text.contains("intro") && text.contains("- Containers"), arguments);
    }
    // absent arguments entirely
    assertTrue(ok("tools/call", "{\"name\":\"api_reference\"}").at("/result/content/0/text").asText()
        .contains("- Containers"));
  }

  @Test
  void apiCallHandsTheArgumentsToTheGatewayAndReturnsItsText() {
    gatewayAnswer = new ApiGateway.Result("HTTP 200\n\n[]", false);

    JsonNode result = ok("tools/call",
        "{\"name\":\"api_call\",\"arguments\":{\"method\":\"GET\",\"path\":\"/api/containers\"}}").get("result");

    assertEquals("HTTP 200\n\n[]", result.at("/content/0/text").asText());
    assertFalse(result.get("isError").asBoolean());
    assertEquals("/api/containers", gatewayCalls.getFirst().get("path").asText());
  }

  @Test
  void aToolFailureIsAResultWithIsErrorNotAJsonRpcError() {
    // the agent has to be able to read the reason and correct itself
    gatewayAnswer = new ApiGateway.Result("HTTP 404\n\n{\"error\":\"nope\"}", true);

    JsonNode out = ok("tools/call", "{\"name\":\"api_call\",\"arguments\":{\"method\":\"GET\",\"path\":\"/api/x\"}}");

    assertFalse(out.has("error"));
    assertTrue(out.at("/result/isError").asBoolean());
    assertTrue(out.at("/result/content/0/text").asText().contains("nope"));
  }

  @Test
  void aCallMissingItsArgumentsReachesTheGatewayAsAnEmptyObject() {
    ok("tools/call", "{\"name\":\"api_call\"}");
    ok("tools/call", "{\"name\":\"api_call\",\"arguments\":null}");

    assertEquals(2, gatewayCalls.size());
    gatewayCalls.forEach(arguments -> assertTrue(arguments.isObject() && arguments.isEmpty()));
  }

  @Test
  void theAuthorizationHeaderReachesTheGatewayVerbatim() {
    controller(McpMode.FULL).handle(
        request("tools/call", "{\"name\":\"api_call\",\"arguments\":{}}"), "Bearer tok-123");
    controller(McpMode.FULL).handle(
        request("tools/call", "{\"name\":\"api_call\",\"arguments\":{}}"), null);

    assertEquals(java.util.Arrays.asList("Bearer tok-123", null), gatewayAuth);
  }

  @Test
  void noResponseCarriesASessionId() {
    // a session id would make the endpoint stateful: clients echo it and expect it to mean something
    McpEndpointController controller = controller(McpMode.FULL);
    for (String body : new String[] {
        request("initialize", "{\"protocolVersion\":\"2025-06-18\"}"), request("ping", null),
        request("tools/list", null), request("nope", null), "{\"method\":\"notifications/initialized\"}",
        "{", "[]", null}) {
      ResponseEntity<JsonNode> response = controller.handle(body, null);

      assertFalse(response.getHeaders().containsKey("Mcp-Session-Id"), String.valueOf(body));
    }
  }

  // ---- the Spring constructor: live routes and the real wiring ---------------------------

  @RestController
  static class Routes {
    @GetMapping("/api/ping")
    String ping() { return "pong"; }

    @PostMapping("/api/ping")
    String pong() { return "pong"; }

    @GetMapping("/mcp-not-api")
    String other() { return "x"; }
  }

  @Test
  void theSpringConstructorServesOnlyApiRoutesFromTheLiveMappingAndCallsBackOverLoopback() throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    List<String> seen = new ArrayList<>();
    server.createContext("/", exchange -> {
      seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
          + exchange.getRequestHeaders().getFirst("Authorization"));
      byte[] body = "{\"pong\":1}".getBytes(UTF_8);
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    try {
      StaticApplicationContext context = new StaticApplicationContext();
      context.registerSingleton("routes", Routes.class);
      RequestMappingHandlerMapping mappings = new RequestMappingHandlerMapping();
      mappings.setApplicationContext(context);
      mappings.afterPropertiesSet();
      StandardEnvironment environment = new StandardEnvironment();
      environment.getPropertySources().addFirst(new MapPropertySource("test",
          java.util.Map.of("local.server.port", server.getAddress().getPort())));

      McpEndpointController controller =
          new McpEndpointController(JSON, "full", "1.2.3", environment, mappings);

      String live = controller.handle(request("tools/call",
          "{\"name\":\"api_reference\",\"arguments\":{\"query\":\"ping\"}}"), null)
          .getBody().at("/result/content/0/text").asText();
      assertTrue(live.contains("GET /api/ping") && live.contains("POST /api/ping"), live);
      assertFalse(live.contains("/mcp-not-api"), live);

      JsonNode call = controller.handle(request("tools/call",
          "{\"name\":\"api_call\",\"arguments\":{\"method\":\"GET\",\"path\":\"/api/ping\"}}"),
          "Bearer wired").getBody();
      assertFalse(call.at("/result/isError").asBoolean());
      assertEquals("HTTP 200\n\n{\"pong\":1}", call.at("/result/content/0/text").asText());
      assertEquals(List.of("GET /api/ping Bearer wired"), seen);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void theSpringConstructorRejectsAnInvalidModeAtStartup() {
    assertThrows(IllegalStateException.class, () -> new McpEndpointController(
        JSON, "reed", "1", new StandardEnvironment(), new RequestMappingHandlerMapping()));
  }

  @Test
  void readModeInTheSpringConstructorStillRefusesWrites() {
    McpEndpointController controller = new McpEndpointController(
        JSON, "read", "1", new StandardEnvironment(), new RequestMappingHandlerMapping());

    JsonNode out = controller.handle(request("tools/call",
        "{\"name\":\"api_call\",\"arguments\":{\"method\":\"DELETE\",\"path\":\"/api/containers/x\"}}"),
        null).getBody();

    assertTrue(out.at("/result/isError").asBoolean());
    assertTrue(out.at("/result/content/0/text").asText().contains("read-only"));
  }
}
