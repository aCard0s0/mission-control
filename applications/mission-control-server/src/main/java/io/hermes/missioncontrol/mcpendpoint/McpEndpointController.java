package io.hermes.missioncontrol.mcpendpoint;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * {@code POST /mcp}: the API as two MCP tools, over Streamable HTTP, holding no state.
 *
 * <p>Hand-rolled JSON-RPC in a plain controller rather than an MCP framework transport. {@code
 * AccessToken} guards by handler type, so a controller method is closed by default; a framework
 * that registers a {@code RouterFunction} would be waved through unauthenticated. With two tools
 * the protocol is five methods, which is less than the framework's configuration would be.
 *
 * <p>Stateless: every answer is one JSON body, no SSE stream, no {@code Mcp-Session-Id}. Nothing
 * is remembered between requests, so {@code tools/list} works without a prior
 * {@code initialize} and a restart loses nothing.
 */
@RestController
@Conditional(McpMode.Enabled.class)
public class McpEndpointController {

  /** Newest first: the first is what a client asking for an unknown version is offered. */
  static final List<String> PROTOCOL_VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");

  static final int PARSE_ERROR = -32700;
  static final int INVALID_REQUEST = -32600;
  static final int METHOD_NOT_FOUND = -32601;
  static final int INVALID_PARAMS = -32602;

  private static final String INSTRUCTIONS =
      "Mission Control operates Hermes agent containers on Docker hosts. Its whole REST API is "
          + "reachable through two tools: call api_reference first to find the route and its "
          + "body shape, then api_call to run it.";

  private final ObjectMapper json;
  private final McpMode mode;
  private final String version;
  private final ApiGateway gateway;
  private final ApiReference reference;

  @Autowired
  public McpEndpointController(
      ObjectMapper json,
      @Value("${mc.mcp.mode:full}") String mode,
      @Value("${mc.version}") String version,
      Environment environment,
      @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings) {
    this(json, McpMode.of(mode), version,
        new ApiGateway(McpMode.of(mode),
            () -> environment.getRequiredProperty("local.server.port", Integer.class)),
        ApiReference.bundled(() -> liveRoutes(mappings)));
  }

  /** Everything handed in, for a test that drives the protocol without Spring. */
  McpEndpointController(
      ObjectMapper json, McpMode mode, String version, ApiGateway gateway, ApiReference reference) {
    this.json = json;
    this.mode = mode;
    this.version = version;
    this.gateway = gateway;
    this.reference = reference;
  }

  /**
   * One JSON-RPC message in, one answer out.
   *
   * <p>The body is taken as a string and parsed here, not bound by Spring, so a malformed one is
   * a JSON-RPC parse error with a 400 rather than the advice's generic "not readable".
   */
  @PostMapping("/mcp")
  public ResponseEntity<JsonNode> handle(
      @RequestBody(required = false) String body,
      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
    JsonNode message;
    try {
      message = body == null || body.isBlank() ? null : json.readTree(body);
    } catch (JsonProcessingException e) {
      message = null;
    }
    if (message == null || message.isMissingNode()) {
      return ResponseEntity.badRequest().body(error(NullNode.getInstance(), PARSE_ERROR, "body is not JSON"));
    }
    if (!message.isObject() || !message.path("method").isTextual()) {
      // a batch array included: MCP dropped batching, and answering half of one is worse
      return ResponseEntity.badRequest().body(error(NullNode.getInstance(), INVALID_REQUEST,
          "expected one JSON-RPC request object with a string method"));
    }

    JsonNode id = message.get("id");
    // a notification (notifications/initialized, cancellations): nothing to answer, and no
    // state here for it to change
    if (id == null) return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    if (!id.isTextual() && !id.isNumber()) {
      return ResponseEntity.badRequest().body(error(NullNode.getInstance(), INVALID_REQUEST,
          "id must be a string or a number"));
    }

    String method = message.get("method").asText();
    JsonNode params = message.path("params");
    try {
      JsonNode result = switch (method) {
        case "initialize" -> initialize(params);
        case "ping" -> json.createObjectNode();
        case "tools/list" -> tools();
        case "tools/call" -> callTool(params, authorization);
        default -> throw new RpcError(METHOD_NOT_FOUND, "method not found: " + method);
      };
      ObjectNode response = envelope(id);
      response.set("result", result);
      return ResponseEntity.ok(response);
    } catch (RpcError e) {
      return ResponseEntity.ok(error(id, e.code, e.getMessage()));
    }
  }

  private ObjectNode initialize(JsonNode params) {
    String asked = params.path("protocolVersion").asText("");
    ObjectNode result = json.createObjectNode();
    result.put("protocolVersion",
        PROTOCOL_VERSIONS.contains(asked) ? asked : PROTOCOL_VERSIONS.getFirst());
    result.putObject("capabilities").putObject("tools");
    result.putObject("serverInfo").put("name", "mission-control").put("version", version);
    result.put("instructions", INSTRUCTIONS);
    return result;
  }

  private JsonNode tools() {
    boolean readOnly = mode == McpMode.READ;
    String methods = readOnly ? "[\"GET\"]" : "[\"GET\", \"POST\", \"PUT\", \"PATCH\", \"DELETE\"]";
    String callAnnotations = readOnly ? "{\"readOnlyHint\": true}" : "{\"destructiveHint\": true}";
    String modeNote = readOnly
        ? " This server is in read-only mode: only GET is allowed."
        : " Mutating calls act on real containers and data; there is no undo.";
    String tools = """
        {"tools": [
          {
            "name": "api_reference",
            "description": "Read the Mission Control API reference. With no query: an overview (authentication, error shape) and the list of sections. With a query (a word such as 'agents' or 'webhooks', or a path such as /api/containers): every section of the reference mentioning it, with each route's method, path, request body and response, plus the matching routes this server actually serves. Call this before api_call to learn a route's exact path and body.",
            "inputSchema": {
              "type": "object",
              "properties": {
                "query": {"type": "string", "description": "Term or path to search for. Omit for the overview."}
              }
            },
            "annotations": {"readOnlyHint": true}
          },
          {
            "name": "api_call",
            "description": "Call one Mission Control REST route and get back 'HTTP <status>', a blank line, then the response body (usually JSON). Use api_reference first to find the route. A status of 400 or more comes back as an error result carrying the server's {\\"error\\": ...} message. Long operations (deploy, update) block until they finish, up to 10 minutes. Bodies over 100 KB are cut.%s",
            "inputSchema": {
              "type": "object",
              "properties": {
                "method": {"type": "string", "enum": %s, "description": "HTTP method."},
                "path": {"type": "string", "description": "Route path only, starting /api/, with path variables filled in, e.g. /api/containers or /api/agents/dh-local/abc123/default/sessions. No query string, no scheme or host."},
                "query": {"type": "object", "additionalProperties": {"type": ["string", "number", "boolean"]}, "description": "Query parameters as name → value, e.g. {\\"hostId\\": \\"dh-local\\", \\"tail\\": 200}."},
                "body": {"description": "JSON request body for POST, PUT and PATCH, as the reference describes it."}
              },
              "required": ["method", "path"]
            },
            "annotations": %s
          }
        ]}
        """.formatted(modeNote, methods, callAnnotations);
    try {
      return json.readTree(tools);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("the tool list is not valid JSON", e);
    }
  }

  private JsonNode callTool(JsonNode params, String authorization) {
    JsonNode arguments = params.path("arguments");
    if (arguments.isMissingNode() || arguments.isNull()) arguments = json.createObjectNode();
    if (!arguments.isObject()) throw new RpcError(INVALID_PARAMS, "arguments must be an object");

    String name = params.path("name").asText("");
    ApiGateway.Result result = switch (name) {
      case "api_reference" -> new ApiGateway.Result(
          reference.lookup(arguments.path("query").isTextual() ? arguments.get("query").asText() : null),
          false);
      case "api_call" -> gateway.call(arguments, authorization);
      default -> throw new RpcError(INVALID_PARAMS, "unknown tool: " + name);
    };
    ObjectNode out = json.createObjectNode();
    out.putArray("content").addObject().put("type", "text").put("text", result.text());
    out.put("isError", result.isError());
    return out;
  }

  private ObjectNode envelope(JsonNode id) {
    ObjectNode response = json.createObjectNode();
    response.put("jsonrpc", "2.0");
    response.set("id", id);
    return response;
  }

  private ObjectNode error(JsonNode id, int code, String message) {
    ObjectNode response = envelope(id);
    response.putObject("error").put("code", code).put("message", message);
    return response;
  }

  /** {@code METHOD /path} for every {@code /api/} route, read when asked rather than at startup,
   *  when the mapping may not be complete yet. */
  private static Set<String> liveRoutes(RequestMappingHandlerMapping mappings) {
    Set<String> routes = new TreeSet<>();
    for (RequestMappingInfo info : mappings.getHandlerMethods().keySet()) {
      for (String pattern : info.getPatternValues()) {
        if (!pattern.startsWith("/api/")) continue;
        info.getMethodsCondition().getMethods()
            .forEach(method -> routes.add(method.name() + " " + pattern));
      }
    }
    return routes;
  }

  /** A JSON-RPC error answering the request it was raised in. */
  private static final class RpcError extends RuntimeException {
    private final int code;

    RpcError(int code, String message) {
      super(message);
      this.code = code;
    }
  }
}
