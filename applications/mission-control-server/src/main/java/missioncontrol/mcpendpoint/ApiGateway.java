package missioncontrol.mcpendpoint;

import com.fasterxml.jackson.databind.JsonNode;
import missioncontrol.agents.api.RedactedOverMcp;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;

/**
 * The {@code api_call} tool: one REST call back into this same server over loopback.
 *
 * <p>Loopback rather than invoking the controllers in-process, so every validation rule, error
 * mapping and the {@code AccessToken} check apply exactly as they do to the dashboard — the
 * caller's own {@code Authorization} header is forwarded, never a server-side credential. What
 * this class adds is the trust boundary in front of that: the caller names a path and nothing
 * else, and the path is checked before any request is built.
 */
public class ApiGateway {

  /** Long enough for deploy and update, which block through the container's readiness. */
  static final Duration TIMEOUT = Duration.ofMinutes(10);

  // ponytail: 100 KB ceiling on the body handed to the agent; send() stops reading at it too.
  // A larger answer (long session histories) wants pagination on that route
  // or a narrower one, not a bigger cap.
  static final int MAX_BODY_CHARS = 100_000;

  private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");

  /** What a path may never carry: anything the servlet container would re-interpret after this
   *  check — encoding, matrix parameters, a query or fragment smuggled into the path, a
   *  backslash some stacks read as a separator — and anything outside printable ASCII. The last
   *  is an allowlist on purpose: U+2028 and friends are neither {@code \s} nor matched by a
   *  regex {@code .}, so they walked a path straight past the secret-route match below. No real
   *  host id, container id or profile name needs them. */
  private static final Pattern FORBIDDEN = Pattern.compile("[^\\x21-\\x7E]|[%;?#\\\\]");

  // ponytail: one fixed cap on calls in flight. Each one holds a Tomcat worker while its loopback
  // request needs a second, so unbounded callers would take every worker and leave none to answer
  // them — the whole server stalls until the timeout. Virtual threads are the upgrade path.
  private static final int MAX_CONCURRENT = 32;

  /**
   * Routes whose purpose is to hand back a secret, refused in every mode. The webhook HMAC secret
   * is the only one: setup, credentials, templates and the MCP catalog mask or omit values. A
   * profile's raw {@code config.yaml} is the other place secrets sit in cleartext, and about
   * twenty routes return it; that one is redacted in the response instead ({@link RedactedOverMcp}),
   * since no path rule could name them all. Matched on any method — only GET is mapped there
   * anyway.
   */
  private static final List<Pattern> SECRET_ROUTES = List.of(
      Pattern.compile("^/api/.*/webhooks/[^/]+/secret/?$", Pattern.DOTALL));

  /**
   * A session export: a whole history as one download. Refused here because of
   * {@link #MAX_BODY_CHARS} — it would arrive cut at 100 KB, and a backup that is short without
   * the reader being able to see by how much is the failure that route exists to prevent.
   */
  private static final Pattern SESSION_EXPORT =
      Pattern.compile("^/api/agents/.*/sessions/export/?$", Pattern.DOTALL);

  private final McpMode mode;
  private final IntSupplier port;
  private final Semaphore inFlight = new Semaphore(MAX_CONCURRENT);
  private final HttpClient http = HttpClient.newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build();

  /**
   * @param port this server's own port, asked on every call: Spring publishes
   *             {@code local.server.port} only once the web server is up, which is after this
   *             object exists, and a test aims it at a loopback stub instead
   */
  public ApiGateway(McpMode mode, IntSupplier port) {
    this.mode = mode;
    this.port = port;
  }

  /** What a tool call answers: the text the agent reads, and whether it is a failure. */
  public record Result(String text, boolean isError) {
    static Result error(String text) {
      return new Result(text, true);
    }
  }

  /**
   * Runs one {@code api_call}. Never throws: a refused argument, a failed request and a status
   * of 400 or more are all a result with {@code isError}, which is what lets the agent read the
   * reason and correct itself.
   *
   * @param arguments     the tool's arguments: {@code method}, {@code path}, {@code query?},
   *                      {@code body?}
   * @param authorization the inbound request's {@code Authorization} header, forwarded verbatim
   */
  public Result call(JsonNode arguments, String authorization) {
    JsonNode methodArg = arguments.path("method");
    JsonNode pathArg = arguments.path("path");
    if (!methodArg.isTextual() || !pathArg.isTextual()) {
      return Result.error("method and path are required strings");
    }
    String method = methodArg.asText().trim().toUpperCase(Locale.ROOT);
    String path = pathArg.asText();

    if (!METHODS.contains(method)) {
      return Result.error("method must be one of GET, POST, PUT, PATCH, DELETE");
    }
    if (mode == McpMode.READ && !method.equals("GET")) {
      return Result.error("this server runs in read-only mode (MC_MCP_MODE=read): only GET is allowed");
    }
    String refusal = refusal(path);
    if (refusal != null) return Result.error(refusal);
    if (SECRET_ROUTES.stream().anyMatch(secret -> secret.matcher(path).matches())) {
      return Result.error("this route returns a secret and is not available over MCP; "
          + "read it in the dashboard instead");
    }

    if (SESSION_EXPORT.matcher(path).matches()) {
      return Result.error("a session export is one download of a whole history and would be "
          + "cut short here; page GET …/sessions with limit and offset and read each session "
          + "with GET …/sessions/{sessionId} instead, or fetch the export outside MCP");
    }

    String query;
    try {
      query = query(arguments.path("query"));
    } catch (IllegalArgumentException e) {
      return Result.error(e.getMessage());
    }

    int ownPort;
    try {
      ownPort = port.getAsInt();
    } catch (IllegalStateException e) {
      // no web server listening (a mock-servlet test context): there is nothing to call back into
      return Result.error("this server's own port is not known: " + e.getMessage());
    }

    URI uri;
    try {
      // scheme, host and port are fixed here; the caller supplies a path and nothing else
      String base = new URI("http", null, "127.0.0.1", ownPort, path, null, null).toString();
      uri = URI.create(query.isEmpty() ? base : base + "?" + query);
    } catch (URISyntaxException | IllegalArgumentException e) {
      return Result.error("path is not a valid URI path: " + e.getMessage());
    }

    JsonNode body = arguments.get("body");
    HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(TIMEOUT)
        .header(RedactedOverMcp.HEADER, "1");
    try {
      if (authorization != null) request.header(HttpHeaders.AUTHORIZATION, authorization);
    } catch (IllegalArgumentException e) {
      // the client refuses a value it cannot put on the wire (CR/LF); the servlet container
      // refuses it first today, but "never throws" should not depend on that
      return Result.error("the Authorization header cannot be forwarded: " + e.getMessage());
    }
    if (body != null && !method.equals("GET") && body.toString().contains(RedactedOverMcp.PLACEHOLDER)) {
      // a config read through here has its secrets replaced; saved back as it is, the
      // placeholder would overwrite every one of them
      return Result.error("body contains " + RedactedOverMcp.PLACEHOLDER + ", which stands for a "
          + "secret this endpoint did not show you. Sending it would overwrite the real value: "
          + "change that setting through its own route, or edit the file in the dashboard");
    }
    if (body == null || body.isNull() || body.isMissingNode()) {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      request.header(HttpHeaders.CONTENT_TYPE, "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
    }

    if (!inFlight.tryAcquire()) {
      return Result.error("too many api_call requests in flight (" + MAX_CONCURRENT
          + "); wait for one to finish and retry");
    }
    Answer response;
    try {
      response = send(request.build());
    } catch (HttpTimeoutException e) {
      return Result.error(method + " " + path + " timed out after " + TIMEOUT.toMinutes() + " minutes");
    } catch (IOException e) {
      return Result.error(method + " " + path + " failed: " + e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.error(method + " " + path + " was interrupted");
    } finally {
      inFlight.release();
    }

    String text = response.body() == null ? "" : response.body();
    if (text.length() > MAX_BODY_CHARS) {
      text = text.substring(0, MAX_BODY_CHARS) + "\n\n[truncated: only the first "
          + MAX_BODY_CHARS + " characters are shown — narrow the request]";
    }
    return new Result("HTTP " + response.statusCode() + "\n\n" + text, response.statusCode() >= 400);
  }

  /** What came back, the body cut at what the cap can show. */
  record Answer(int statusCode, String body) {}

  /**
   * Sends the request. Package-private and non-static so a test can substitute it: every path,
   * method and mode guard above sits before this call, and a test that cannot stop it here has
   * to stand up the whole application to prove a refused path never left this class.
   */
  Answer send(HttpRequest request) throws IOException, InterruptedException {
    // read no further than the cap can show (4 bytes is the widest UTF-8 character): a log tail
    // or session history of any size would otherwise sit whole in the heap, twice, to be cut
    //
    // Read after send() returns, not in a body subscriber: closing the stream early cancels the
    // exchange, and inside send() that cancellation could win and fail an answer already read.
    HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    try (InputStream in = response.body()) {
      return new Answer(response.statusCode(),
          new String(in.readNBytes(MAX_BODY_CHARS * 4 + 4), StandardCharsets.UTF_8));
    }
  }

  /** Why a path is refused, or null when it is acceptable. */
  private static String refusal(String path) {
    if (!path.startsWith("/api/")) return "path must start with /api/ — e.g. /api/containers";
    if (FORBIDDEN.matcher(path).find()) {
      return "path may not contain %, ;, ?, #, \\, whitespace or anything outside printable ASCII — "
          + "put query parameters in the query argument";
    }
    // '.' segments too: the container normalises /a/./b to /a/b after this check, which would
    // walk a path around the secret-route match below
    if (path.contains("..") || path.contains("//") || path.contains("/./") || path.endsWith("/.")) {
      return "path may not contain '..', '//' or '.' segments";
    }
    return null;
  }

  /** The query object as an encoded query string; values must be strings, numbers or booleans. */
  private static String query(JsonNode query) {
    if (query.isMissingNode() || query.isNull()) return "";
    if (!query.isObject()) {
      throw new IllegalArgumentException("query must be an object of name → string/number/boolean");
    }
    List<String> pairs = new ArrayList<>();
    for (Map.Entry<String, JsonNode> entry : query.properties()) {
      JsonNode value = entry.getValue();
      if (!value.isValueNode() || value.isNull()) {
        throw new IllegalArgumentException(
            "query." + entry.getKey() + " must be a string, number or boolean");
      }
      pairs.add(encode(entry.getKey()) + "=" + encode(value.asText()));
    }
    return String.join("&", pairs);
  }

  /** Encoded here rather than by {@link URI}'s constructor, which would leave '&' and '=' in a
   *  value to split it into two parameters. */
  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
