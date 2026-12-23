package io.hermes.missioncontrol.mcpendpoint;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.hermes.missioncontrol.agents.api.RedactedOverMcp;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The trust boundary in front of {@code api_call}: what a caller-supplied path may become.
 *
 * <p>Every refusal is asserted by what the loopback server saw — nothing — not by the message
 * alone, because a guard that returns an error and still sends is the failure that matters. The
 * server is a real JDK {@code HttpServer}: status, headers and the encoded query behave as they
 * do against the real API.
 */
class ApiGatewayTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private HttpServer server;
  private int status = 200;
  private String responseBody = "{\"ok\":true}";
  private final List<Seen> seen = new CopyOnWriteArrayList<>();

  /** One request as the server received it. */
  private record Seen(String method, URI uri, com.sun.net.httpserver.Headers headers, String body) {}

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI(),
          exchange.getRequestHeaders(), new String(exchange.getRequestBody().readAllBytes(), UTF_8)));
      respond(exchange);
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
    Thread.interrupted(); // a test that exercises the interrupt path must not leak the flag
  }

  private void respond(HttpExchange exchange) throws IOException {
    byte[] bytes = responseBody.getBytes(UTF_8);
    if (bytes.length == 0) {
      exchange.sendResponseHeaders(status, -1);
    } else {
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
    }
    exchange.close();
  }

  private ApiGateway gateway(McpMode mode) {
    return new ApiGateway(mode, () -> server.getAddress().getPort());
  }

  private ApiGateway full() {
    return gateway(McpMode.FULL);
  }

  private static JsonNode args(String json) {
    try {
      return JSON.readTree(json);
    } catch (IOException e) {
      throw new IllegalArgumentException(e);
    }
  }

  private static JsonNode get(String path) {
    return JSON.createObjectNode().put("method", "GET").put("path", path);
  }

  private void assertRefusedBeforeSending(ApiGateway.Result result) {
    assertTrue(result.isError(), result.text());
    assertTrue(seen.isEmpty(), "a request reached the server: " + seen);
  }

  // ---- rejections ----------------------------------------------------------------------

  @Test
  void aPathNotUnderApiIsRefusedBeforeAnythingIsSent() {
    for (String path : new String[] {"/health", "/api", "api/containers", "/apix/containers", "/mcp", ""}) {
      assertRefusedBeforeSending(full().call(get(path), null));
    }
    assertTrue(full().call(get("/health"), null).text().contains("/api/"));
  }

  @Test
  void anAbsoluteUrlOrHostFormIsNeverFollowed() {
    // the caller names a path and nothing else: scheme, host and port are fixed to loopback
    for (String path : new String[] {
        "http://evil.example/api/x", "https://evil.example/api/x", "//evil.example/api/x",
        "@evil.example/api/x", "evil.example@127.0.0.1/api/x", "/api//evil.example/x"}) {
      assertRefusedBeforeSending(full().call(get(path), null));
    }
  }

  @Test
  void anAtSignInsideTheApiPathStaysAPathAndNeverBecomesAHost() {
    // not refused, but it must land on this server, as a path, however it looks
    ApiGateway.Result result = full().call(get("/api/@evil.example/x"), null);

    assertFalse(result.isError(), result.text());
    assertEquals(1, seen.size());
    assertEquals("/api/@evil.example/x", seen.getFirst().uri().getRawPath());
  }

  @Test
  void dotSegmentsAreRefusedBeforeTheContainerCanNormaliseThemPastAGuard() {
    // /a/./b becomes /a/b in the servlet container, after the secret-route match has run
    for (String path : new String[] {
        "/api/../health", "/api/a/..", "/api/a/../b", "/api/..", "/api/a/./b", "/api/a/.", "/api/./a",
        "/api/a/./webhooks/x/secret"}) {
      assertRefusedBeforeSending(full().call(get(path), null));
    }
  }

  @Test
  void doubleSlashIsRefused() {
    assertRefusedBeforeSending(full().call(get("/api//containers"), null));
    assertRefusedBeforeSending(full().call(get("/api/containers//"), null));
  }

  @Test
  void charactersTheContainerWouldReinterpretAreRefused() {
    // % (encoded dots and slashes), ; (matrix parameters), ? and # (a query or fragment hidden in
    // the path), a backslash, whitespace and control characters
    for (String path : new String[] {
        "/api/%2e%2e/health", "/api/a%2Fb", "/api/a;jsessionid=1", "/api/a?x=1", "/api/a#frag",
        "/api/a\\b", "/api/a b", "/api/a\tb", "/api/a\nb", "/api/a\r\nHost: x", "/api/a\u0000b",
        "/api/a\u007fb", "/api/ "}) {
      assertRefusedBeforeSending(full().call(get(path), null));
    }
  }

  @Test
  void nothingOutsidePrintableAsciiIsAllowedInAPath() {
    // U+2028, U+2029 and U+0085 are not \s and are not matched by a regex '.', so a path carrying
    // one slipped past both the character check and the secret-route match, and Tomcat decoded it
    // back into a segment Spring routed to the secret handler
    for (String path : new String[] {
        "/api/agents/h/c/n\u2028/webhooks/r/secret", "/api/agents/h\u0085/c/n/webhooks/r/secret",
        "/api/agents/h/c/n\u2029/webhooks/r/secret", "/api/a\u00a0b", "/api/caf\u00e9",
        "/api/a\uD800b"}) {
      assertRefusedBeforeSending(full().call(get(path), null));
    }
  }

  @Test
  void aBodyFarOverTheCapIsNotReadWhole() throws Exception {
    // without the bounded read a multi-megabyte log tail sits in the heap whole, twice, on a
    // 512 MB container that exits on its first OutOfMemoryError
    responseBody = "a".repeat(ApiGateway.MAX_BODY_CHARS * 10);
    HttpRequest request = HttpRequest.newBuilder(
        java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/x")).build();

    String read = new ApiGateway(McpMode.FULL, () -> 1).send(request).body();

    assertTrue(read.length() <= ApiGateway.MAX_BODY_CHARS * 4 + 4, "read " + read.length());
    assertTrue(read.length() > ApiGateway.MAX_BODY_CHARS);
  }

  @Test
  void callsBeyondTheInFlightCapAreRefusedRatherThanQueued() throws Exception {
    // each call holds one server thread and needs a second for its loopback request: unbounded,
    // enough of them take every worker and nothing is left to answer any of them
    java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(32);
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    ApiGateway gateway = new ApiGateway(McpMode.FULL, () -> 1) {
      @Override
      HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        entered.countDown();
        release.await();
        throw new IOException("released");
      }
    };
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(32)) {
      for (int i = 0; i < 32; i++) pool.submit(() -> gateway.call(get("/api/x"), null));
      assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));

      ApiGateway.Result result = gateway.call(get("/api/x"), null);

      assertTrue(result.isError());
      assertTrue(result.text().contains("in flight"), result.text());
      release.countDown();
    }
    // the permits come back: a failed call must not leak one
    assertTrue(gateway.call(get("/api/x"), null).text().contains("released"));
  }

  @Test
  void missingOrNonStringMethodOrPathIsRefused() {
    for (String arguments : new String[] {
        "{}", "{\"path\":\"/api/x\"}", "{\"method\":\"GET\"}", "{\"method\":1,\"path\":\"/api/x\"}",
        "{\"method\":\"GET\",\"path\":1}", "{\"method\":null,\"path\":\"/api/x\"}",
        "{\"method\":\"GET\",\"path\":[\"/api/x\"]}", "{\"method\":{},\"path\":\"/api/x\"}"}) {
      ApiGateway.Result result = full().call(args(arguments), null);
      assertRefusedBeforeSending(result);
      assertTrue(result.text().contains("required"), arguments);
    }
  }

  @Test
  void aMethodOutsideTheAllowlistIsRefused() {
    for (String method : new String[] {"HEAD", "OPTIONS", "TRACE", "CONNECT", "FETCH", "", "GET POST"}) {
      assertRefusedBeforeSending(full().call(
          JSON.createObjectNode().put("method", method).put("path", "/api/x"), null));
    }
  }

  @Test
  void readModeRefusesEveryMethodButGet() {
    ApiGateway read = gateway(McpMode.READ);
    for (String method : new String[] {"POST", "PUT", "PATCH", "DELETE", "post", " delete "}) {
      ApiGateway.Result result = read.call(
          JSON.createObjectNode().put("method", method).put("path", "/api/containers"), null);
      assertRefusedBeforeSending(result);
      assertTrue(result.text().contains("MC_MCP_MODE=read"), result.text());
    }
  }

  @Test
  void readModeStillLetsAGetThrough() {
    ApiGateway.Result result = gateway(McpMode.READ).call(get("/api/containers"), null);

    assertFalse(result.isError(), result.text());
    assertEquals("GET", seen.getFirst().method());
  }

  @Test
  void theWebhookSecretRouteIsRefusedInEveryModeAndSpelling() {
    // the one route whose purpose is to return a secret; refused even for GET, even in full
    for (McpMode mode : new McpMode[] {McpMode.FULL, McpMode.READ}) {
      for (String path : new String[] {
          "/api/agents/dh-local/c1/default/webhooks/my-route/secret",
          "/api/agents/dh-local/c1/default/webhooks/my-route/secret/",
          "/api/x/webhooks/r/secret"}) {
        ApiGateway.Result result = gateway(mode).call(get(path), null);
        assertRefusedBeforeSending(result);
        assertTrue(result.text().contains("secret"), result.text());
      }
    }
  }

  @Test
  void aSessionExportIsRefusedRatherThanReturnedCutShort() {
    // a whole history as one body would be truncated at the cap; the listing it points to
    // instead says how many sessions there are, so the caller can tell when it has them all
    for (String path : new String[] {
        "/api/agents/dh-local/c1/default/sessions/export",
        "/api/agents/dh-local/c1/sessions/export",
        "/api/agents/dh-local/c1/sessions/export/"}) {
      ApiGateway.Result result = full().call(get(path), null);
      assertRefusedBeforeSending(result);
      assertTrue(result.text().contains("limit and offset"), result.text());
    }
  }

  @Test
  void theSecretRefusalAppliesWhateverTheMethod() {
    assertRefusedBeforeSending(full().call(JSON.createObjectNode().put("method", "POST")
        .put("path", "/api/a/b/c/webhooks/r/secret"), null));
  }

  @Test
  void aNeighbouringWebhookRouteIsNotMistakenForTheSecret() {
    // only {route}/secret is refused; listing and creating webhooks must keep working
    ApiGateway.Result result = full().call(get("/api/agents/h/c/p/webhooks/my-route/secrets"), null);

    assertFalse(result.isError(), result.text());
    assertEquals(1, seen.size());
  }

  @Test
  void aQueryThatIsNotAnObjectOfScalarsIsRefusedBeforeSending() {
    for (String query : new String[] {"\"a=b\"", "[1]", "5", "{\"a\":[1]}", "{\"a\":{\"b\":1}}", "{\"a\":null}"}) {
      ApiGateway.Result result = full().call(
          args("{\"method\":\"GET\",\"path\":\"/api/x\",\"query\":" + query + "}"), null);
      assertRefusedBeforeSending(result);
      assertTrue(result.text().contains("query"), query);
    }
  }

  // ---- behaviour -----------------------------------------------------------------------

  @Test
  void theCallersAuthorizationIsForwardedVerbatim() {
    full().call(get("/api/containers"), "Bearer s3cret-token");

    assertEquals("Bearer s3cret-token", seen.getFirst().headers().getFirst("Authorization"));
  }

  @Test
  void everyLoopbackRequestSaysItCameThroughTheGateway() {
    // the marker is what keeps a profile's config.yaml, and the secrets in it, out of the answer;
    // one call without it hands the whole file to the agent
    full().call(get("/api/agents"), "Bearer t");
    full().call(args("{\"method\":\"PUT\",\"path\":\"/api/agents/h/c/p/config\",\"body\":{}}"), null);

    assertEquals(2, seen.size());
    for (Seen request : seen) {
      assertEquals("1", request.headers().getFirst(RedactedOverMcp.HEADER), request.method());
    }
  }

  @Test
  void aWriteCarryingTheRedactionPlaceholderIsRefusedBeforeItCanOverwriteASecret() {
    // the config an agent reads has its secrets replaced; PUT back unchanged, the placeholder
    // would be saved over every one of them
    String yaml = "mcp_servers:\\n  x:\\n    headers:\\n      Authorization: " + RedactedOverMcp.PLACEHOLDER;
    for (String method : List.of("PUT", "POST", "PATCH", "DELETE")) {
      ApiGateway.Result result = full().call(args("{\"method\":\"" + method
          + "\",\"path\":\"/api/agents/h/c/p/config\",\"body\":{\"configYaml\":\"" + yaml + "\"}}"), null);

      assertRefusedBeforeSending(result);
      assertTrue(result.text().contains("overwrite"), result.text());
    }
  }

  @Test
  void aWriteWithoutThePlaceholderGoesThrough() {
    ApiGateway.Result result = full().call(args("{\"method\":\"PUT\",\"path\":"
        + "\"/api/agents/h/c/p/config\",\"body\":{\"configYaml\":\"model:\\n  default: m\"}}"), null);

    assertFalse(result.isError(), result.text());
    assertEquals(1, seen.size());
  }

  @Test
  void noAuthorizationIsInventedWhenTheCallerSentNone() {
    // a server-side credential here would turn a missing token into a working one
    full().call(get("/api/containers"), null);

    assertFalse(seen.getFirst().headers().containsKey("Authorization"));
  }

  @Test
  void eachQueryValueArrivesAsOneParameterWhateverItContains() {
    JsonNode arguments = args("{\"method\":\"GET\",\"path\":\"/api/x\","
        + "\"query\":{\"q\":\"a&b=c d\",\"name\":\"caf\u00e9 \u2603\",\"tail\":200,\"all\":true,\"k&=\":\"v\"}}");

    full().call(arguments, null);

    URI uri = seen.getFirst().uri();
    assertEquals("/api/x", uri.getPath());
    assertEquals(
        "q=a%26b%3Dc%20d&name=caf%C3%A9%20%E2%98%83&tail=200&all=true&k%26%3D=v", uri.getRawQuery());
    // and a server decoding it gets exactly five parameters back
    assertEquals(5, uri.getRawQuery().split("&").length);
    assertEquals("a&b=c d", decode(uri.getRawQuery().split("&")[0].substring(2)));
  }

  private static String decode(String value) {
    return java.net.URLDecoder.decode(value, UTF_8);
  }

  @Test
  void anEmptyOrNullQueryAddsNoQuestionMark() {
    full().call(args("{\"method\":\"GET\",\"path\":\"/api/x\",\"query\":{}}"), null);
    full().call(args("{\"method\":\"GET\",\"path\":\"/api/y\",\"query\":null}"), null);

    assertNull(seen.get(0).uri().getRawQuery());
    assertNull(seen.get(1).uri().getRawQuery());
  }

  @Test
  void aJsonBodyArrivesWithAJsonContentType() {
    JsonNode arguments = args("{\"method\":\"POST\",\"path\":\"/api/x\",\"body\":{\"name\":\"a b\",\"n\":[1,2]}}");

    full().call(arguments, null);

    Seen request = seen.getFirst();
    assertEquals("POST", request.method());
    assertEquals("application/json", request.headers().getFirst("Content-Type"));
    assertEquals("{\"name\":\"a b\",\"n\":[1,2]}", request.body());
  }

  @Test
  void aBodyThatIsAStringOrFalsyValueIsStillSentAsJson() {
    full().call(args("{\"method\":\"PUT\",\"path\":\"/api/x\",\"body\":\"text\"}"), null);
    full().call(args("{\"method\":\"PUT\",\"path\":\"/api/x\",\"body\":false}"), null);

    assertEquals("\"text\"", seen.get(0).body());
    assertEquals("false", seen.get(1).body());
  }

  @Test
  void noBodyMeansNoContentTypeAndAnEmptyEntity() {
    full().call(get("/api/x"), null);
    full().call(args("{\"method\":\"DELETE\",\"path\":\"/api/x\",\"body\":null}"), null);

    for (Seen request : seen) {
      assertFalse(request.headers().containsKey("Content-Type"), request.method());
      assertEquals("", request.body());
    }
  }

  @Test
  void aStatusOfFourHundredOrMoreIsAnErrorResultCarryingTheStatusAndBody() {
    status = 404;
    responseBody = "{\"error\":\"no such container\"}";

    ApiGateway.Result result = full().call(get("/api/containers/x"), null);

    assertTrue(result.isError());
    assertEquals("HTTP 404\n\n{\"error\":\"no such container\"}", result.text());
  }

  @Test
  void aServerErrorIsAnErrorResultToo() {
    status = 502;

    assertTrue(full().call(get("/api/x"), null).isError());
  }

  @Test
  void aSuccessIsNotAnErrorAndAnEmptyBodyIsFine() {
    status = 204;
    responseBody = "";

    ApiGateway.Result result = full().call(get("/api/x"), null);

    assertFalse(result.isError());
    assertEquals("HTTP 204\n\n", result.text());
  }

  @Test
  void theLastSuccessStatusBelowTheErrorLineIsStillASuccess() {
    status = 399;

    assertFalse(full().call(get("/api/x"), null).isError());
    status = 400;
    assertTrue(full().call(get("/api/x"), null).isError());
  }

  @Test
  void aBodyOverTheCapIsTruncatedWithANoteSayingSo() {
    responseBody = "a".repeat(ApiGateway.MAX_BODY_CHARS + 1);

    ApiGateway.Result result = full().call(get("/api/x"), null);

    assertFalse(result.isError());
    assertTrue(result.text().contains("[truncated: only the first " + ApiGateway.MAX_BODY_CHARS
        + " characters are shown"), "no note");
    assertTrue(result.text().startsWith("HTTP 200\n\n" + "a".repeat(ApiGateway.MAX_BODY_CHARS) + "\n\n["));
    assertFalse(result.text().contains("a".repeat(ApiGateway.MAX_BODY_CHARS + 1)));
  }

  @Test
  void aBodyExactlyAtTheCapIsNotTruncated() {
    responseBody = "a".repeat(ApiGateway.MAX_BODY_CHARS);

    ApiGateway.Result result = full().call(get("/api/x"), null);

    assertEquals("HTTP 200\n\n" + responseBody, result.text());
  }

  @Test
  void aMethodIsNormalisedToUpperCaseAndTrimmed() {
    full().call(JSON.createObjectNode().put("method", " get ").put("path", "/api/x"), null);
    full().call(JSON.createObjectNode().put("method", "pAtCh").put("path", "/api/y"), null);

    assertEquals("GET", seen.get(0).method());
    assertEquals("PATCH", seen.get(1).method());
  }

  @Test
  void aRefusedConnectionIsAToolErrorNotAnException() throws IOException {
    int closed;
    try (ServerSocket socket = new ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    ApiGateway gateway = new ApiGateway(McpMode.FULL, () -> closed);

    ApiGateway.Result result = gateway.call(get("/api/x"), null);

    assertTrue(result.isError());
    assertTrue(result.text().startsWith("GET /api/x failed"), result.text());
  }

  @Test
  void anUnknownOwnPortIsAToolErrorNotAnException() {
    // Environment.getRequiredProperty throws IllegalStateException before the web server is up
    ApiGateway gateway = new ApiGateway(McpMode.FULL, () -> {
      throw new IllegalStateException("required key [local.server.port] not found");
    });

    ApiGateway.Result result = gateway.call(get("/api/x"), null);

    assertTrue(result.isError());
    assertTrue(result.text().contains("own port is not known"), result.text());
    assertTrue(result.text().contains("local.server.port"), result.text());
  }

  @Test
  void aTransportFailureIsAToolError() {
    ApiGateway gateway = sending(() -> {
      throw new IOException("connection reset");
    });

    ApiGateway.Result result = gateway.call(get("/api/x"), null);

    assertTrue(result.isError());
    assertEquals("GET /api/x failed: java.io.IOException: connection reset", result.text());
  }

  @Test
  void aTimeoutIsNamedAsOneWithItsLimit() {
    ApiGateway gateway = sending(() -> {
      throw new HttpTimeoutException("request timed out");
    });

    ApiGateway.Result result = gateway.call(get("/api/x"), null);

    assertTrue(result.isError());
    assertEquals("GET /api/x timed out after 10 minutes", result.text());
  }

  @Test
  void anInterruptIsAToolErrorAndTheInterruptFlagIsRestored() {
    ApiGateway gateway = sending(() -> {
      throw new InterruptedException("stop");
    });

    ApiGateway.Result result = gateway.call(get("/api/x"), null);

    assertTrue(result.isError());
    assertTrue(result.text().contains("interrupted"), result.text());
    // swallowing it would hide a shutdown from the request thread's owner
    assertTrue(Thread.currentThread().isInterrupted());
  }

  @Test
  void aResponseWithNoBodyReadsAsEmpty() {
    ApiGateway gateway = new ApiGateway(McpMode.FULL, () -> 1) {
      @Override
      HttpResponse<String> send(HttpRequest request) {
        return new StubResponse(200, null);
      }
    };

    assertEquals("HTTP 200\n\n", gateway.call(get("/api/x"), null).text());
  }

  @Test
  void whateverPathIsAcceptedTheRequestStillAimsAtThisServersOwnLoopbackPort() {
    List<HttpRequest> sent = new CopyOnWriteArrayList<>();
    ApiGateway gateway = new ApiGateway(McpMode.FULL, () -> 4321) {
      @Override
      HttpResponse<String> send(HttpRequest request) {
        sent.add(request);
        return new StubResponse(200, "{}");
      }
    };

    // everything a URI could read as an authority, a port, credentials or a second URL. The
    // gateway may refuse any of these; what it may not do is send one somewhere else
    for (String path : List.of("/api/a/b", "/api/@evil.example/x", "/api/user:pw@evil.example",
        "/api/evil.example:80/x", "/api/x:9999", "/api/[::1]:80/x", "/api/http:/evil.example/x",
        "/api/~root", "/api/a=b&c=d", "/api/$(id)", "/api/{id}", "/api/a|b^c`d", "/api/\"q\"<x>",
        "/api/.hidden", "/api/x./y", "/api/a,b", "/api/a+b", "/api/a!b*c'd(e)", "/api/a:b@c")) {
      sent.clear();
      ApiGateway.Result result = gateway.call(get(path), "Bearer t");

      if (sent.isEmpty()) {
        assertTrue(result.isError(), path + " was neither sent nor refused");
        continue;
      }
      URI uri = sent.getFirst().uri();
      assertEquals("http", uri.getScheme(), path);
      assertEquals("127.0.0.1", uri.getHost(), path);
      assertEquals(4321, uri.getPort(), path);
      assertNull(uri.getUserInfo(), path);
      assertEquals(path, uri.getPath(), path);
      assertNull(uri.getQuery(), path);
      assertNull(uri.getFragment(), path);
    }
  }

  @Test
  void theQueryIsAppendedToThatAddressAndTheRequestCarriesTheTimeout() {
    List<HttpRequest> sent = new CopyOnWriteArrayList<>();
    ApiGateway gateway = new ApiGateway(McpMode.FULL, () -> 4321) {
      @Override
      HttpResponse<String> send(HttpRequest request) {
        sent.add(request);
        return new StubResponse(200, "{}");
      }
    };

    gateway.call(args("{\"method\":\"GET\",\"path\":\"/api/a/b\",\"query\":{\"x\":\"1\"}}"), "Bearer t");

    HttpRequest request = sent.getFirst();
    assertEquals("http://127.0.0.1:4321/api/a/b?x=1", request.uri().toString());
    assertEquals(Optional.of(ApiGateway.TIMEOUT), request.timeout());
  }

  @Test
  void aRedirectIsReturnedAsIsNotFollowed() {
    // following one would let a route steer the gateway off the loopback host
    server.removeContext("/");
    server.createContext("/", exchange -> {
      seen.add(new Seen(exchange.getRequestMethod(), exchange.getRequestURI(),
          exchange.getRequestHeaders(), ""));
      exchange.getResponseHeaders().add("Location", "http://evil.example/");
      exchange.sendResponseHeaders(302, -1);
      exchange.close();
    });

    ApiGateway.Result result = full().call(get("/api/x"), null);

    assertEquals("HTTP 302\n\n", result.text());
    assertEquals(1, seen.size());
  }

  @Test
  void anAuthorizationValueTheClientRejectsIsAToolErrorNotAnException() {
    ApiGateway.Result result = full().call(get("/api/x"), "Bearer a\r\nX-Injected: 1");

    assertTrue(result.isError());
    assertTrue(seen.isEmpty());
  }

  private ApiGateway sending(ThrowingSend send) {
    return new ApiGateway(McpMode.FULL, () -> 1) {
      @Override
      HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        send.run();
        return null;
      }
    };
  }

  @FunctionalInterface
  private interface ThrowingSend {
    void run() throws IOException, InterruptedException;
  }

  private record StubResponse(int statusCode, String body) implements HttpResponse<String> {
    @Override public HttpRequest request() { return null; }
    @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
    @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
    @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
    @Override public URI uri() { return URI.create("http://127.0.0.1/"); }
    @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
  }
}
