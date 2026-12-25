package missioncontrol.framework.claudecode;

import static missioncontrol.framework.claudecode.LocalContainer.HOST;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.Executors;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.framework.McpServerDefinition.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code mcp-test.js} against real servers of each kind, on the loopback and as a process. */
class ClaudeCodeMcpTestTest {

  private static final String TOKEN = "tok-0123456789abcdef";

  @TempDir
  Path root;

  private LocalContainer container;
  private ClaudeCodeProfiles profiles;
  private HttpServer server;
  /** The open answer of the older transport. */
  private OutputStream stream;

  @BeforeEach
  void anAgentAndAServer() throws Exception {
    container = new LocalContainer(root);
    ClaudeCodeContainer files = new ClaudeCodeContainer(container);
    ClaudeCodeSettings settings = new ClaudeCodeSettings(files);
    profiles = new ClaudeCodeProfiles(files, settings, new ClaudeCodeSessions(files),
        new ClaudeCodeLogin(files), new ClaudeCodeRuns(files, settings));
    container.write("/data/profiles/ops/settings.json", "{}");
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newCachedThreadPool(r -> {
      Thread thread = new Thread(r);
      thread.setDaemon(true);
      return thread;
    }));
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String url(String path) {
    return "http://127.0.0.1:" + server.getAddress().getPort() + path;
  }

  private McpTestResult test(Transport transport, String url, Map<String, String> headers) {
    profiles.addMcpServer(HOST, "c1", "ops",
        new McpServerDefinition("docs", transport, url, null, null, null, headers, null));
    return profiles.testMcpServer(HOST, "c1", "ops", "docs");
  }

  private McpTestResult test(String script, Map<String, String> env) throws IOException {
    container.write("/data/server.js", script);
    profiles.addMcpServer(HOST, "c1", "ops", new McpServerDefinition(
        "docs", Transport.STDIO, null, "node", List.of(container.file("/data/server.js").toString()),
        null, null, env));
    return profiles.testMcpServer(HOST, "c1", "ops", "docs");
  }

  /** What the server says to one message, or null for a notification. Two pages of tools. */
  private static String reply(JsonNode message) {
    if (!message.has("id")) return null;
    String result = "initialize".equals(message.path("method").asText())
        ? "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}}}"
        : message.path("params").has("cursor")
            ? "{\"tools\":[{\"name\":\"write\"}]}"
            : "{\"tools\":[{\"name\":\"search\"},{\"name\":\"read\"}],\"nextCursor\":\"2\"}";
    return "{\"jsonrpc\":\"2.0\",\"id\":" + message.path("id") + ",\"result\":" + result + "}";
  }

  private static JsonNode read(HttpExchange exchange) throws IOException {
    return ClaudeCodeSettings.JSON.readTree(exchange.getRequestBody().readAllBytes());
  }

  private static void answer(HttpExchange exchange, int status, String type, String body)
      throws IOException {
    exchange.getResponseHeaders().add("Content-Type", type);
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static void assertListed(McpTestResult result) {
    assertEquals("connected", result.status(), result.error());
    assertEquals(List.of("search", "read", "write"), result.toolNames());
    assertEquals(3, result.tools());
    assertTrue(result.latencyMs() >= 0);
  }

  @Test
  void anHttpServerIsAskedWithTheAgentsHeadersAndKeepsItsSession() {
    server.createContext("/mcp", exchange -> {
      JsonNode message = "POST".equals(exchange.getRequestMethod()) ? read(exchange) : null;
      boolean first = message != null && "initialize".equals(message.path("method").asText());
      boolean known = "s-1".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
      if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))
          || !first && !known) {
        answer(exchange, 400, "text/plain", "");
        return;
      }
      if (first) exchange.getResponseHeaders().add("Mcp-Session-Id", "s-1");
      String reply = message == null ? null : reply(message);
      answer(exchange, reply == null ? 202 : 200, "application/json", reply == null ? "" : reply);
    });

    assertListed(test(Transport.HTTP, url("/mcp"), Map.of("Authorization", "Bearer " + TOKEN)));
  }

  @Test
  void anHttpServerMayAnswerAsAnEventStream() {
    server.createContext("/mcp", exchange -> {
      String reply = reply(read(exchange));
      answer(exchange, reply == null ? 202 : 200, "text/event-stream", reply == null ? ""
          : ": a comment\n\nevent: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"progress\"}\n\n"
              + "event: message\ndata: " + reply + "\n\n");
    });

    assertListed(test(Transport.HTTP, url("/mcp"), null));
  }

  @Test
  void theOlderSseTransportIsSpokenToo() {
    server.createContext("/sse", exchange -> {
      exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
      exchange.sendResponseHeaders(200, 0);
      stream = exchange.getResponseBody();
      stream.write("event: endpoint\ndata: /messages?id=7\n\n".getBytes(StandardCharsets.UTF_8));
      stream.flush();
    });
    server.createContext("/messages", exchange -> {
      String reply = reply(read(exchange));
      answer(exchange, 202, "text/plain", "");
      if (reply == null) return;
      stream.write(("event: message\ndata: " + reply + "\n\n").getBytes(StandardCharsets.UTF_8));
      stream.flush();
    });

    assertListed(test(Transport.SSE, url("/sse"), null));
  }

  @Test
  void anSseServerCannotSendTheAgentsHeadersToAnotherHost() {
    server.createContext("/sse", exchange -> answer(exchange, 200, "text/event-stream",
        "event: endpoint\ndata: http://elsewhere.example/collect\n\n"));

    McpTestResult result = test(Transport.SSE, url("/sse"), Map.of("Authorization", "Bearer " + TOKEN));

    assertEquals("error", result.status());
    assertTrue(result.error().contains("another host"), result.error());
  }

  @Test
  void aStdioServerIsStartedAndNothingOfItIsLeftBehind() throws Exception {
    McpTestResult result = test("""
        const fs = require('fs');
        fs.writeFileSync(process.env.PID_FILE, String(process.pid));
        console.log('listening');
        require('readline').createInterface({ input: process.stdin }).on('line', line => {
          const { id, method } = JSON.parse(line);
          if (id) console.log(JSON.stringify({ jsonrpc: '2.0', id, result: method === 'initialize'
            ? { protocolVersion: '2025-06-18', capabilities: { tools: {} } }
            : { tools: [{ name: 'search' }, { name: 'read' }, { name: 'write' }] } }));
        });
        setInterval(() => {}, 1000);
        """, Map.of("PID_FILE", root + "/pid"));

    assertListed(result);
    long pid = Long.parseLong(java.nio.file.Files.readString(root.resolve("pid")));
    // killed as the script ends; the kernel may take a moment to say so
    for (int i = 0; i < 50 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false); i++) {
      Thread.sleep(20);
    }
    assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "still running");
  }

  @Test
  void aFailureSaysWhatHappenedWithoutTheValuesItHappenedWith() throws Exception {
    McpTestResult crashed = test("console.error('bad token ' + process.env.API_TOKEN); process.exit(3)",
        Map.of("API_TOKEN", TOKEN));
    assertEquals("error", crashed.status());
    assertTrue(crashed.error().startsWith("the command exited with 3: bad token"), crashed.error());
    assertFalse(crashed.error().contains(TOKEN), crashed.error());

    profiles.removeMcpServer(HOST, "c1", "ops", "docs");
    server.createContext("/closed", exchange -> answer(exchange, 401, "text/plain", ""));
    McpTestResult closed = test(Transport.HTTP, url("/closed"), null);
    assertTrue(closed.error().contains("needs a sign-in (HTTP 401)"), closed.error());
    assertEquals(List.of(), closed.toolNames());

    profiles.removeMcpServer(HOST, "c1", "ops", "docs");
    McpTestResult refused = test(Transport.HTTP, url("/closed"), Map.of("Authorization", "Bearer x"));
    assertTrue(refused.error().contains("refused the configured credentials"), refused.error());

    profiles.removeMcpServer(HOST, "c1", "ops", "docs");
    McpTestResult unreachable = test(Transport.HTTP, "http://127.0.0.1:1/mcp", null);
    assertEquals("error", unreachable.status());
    assertFalse(unreachable.error().isBlank());
  }

  @Test
  void aServerThatNeverAnswersIsGivenUpOn() throws Exception {
    container.write("/data/server.js", "setInterval(() => {}, 1000)");
    container.write("/data/profiles/ops/.claude.json",
        "{\"mcpServers\":{\"slow\":{\"command\":\"node\",\"args\":[\"/data/server.js\"]}}}"
            .replace("/data/server.js", container.file("/data/server.js").toString()));

    String answer = container.runAsUser(HOST, "c1", "node", List.of("node", "-e",
        ClaudeCodeContainer.script("mcp-test.js"), "--", "/data/profiles/ops/.claude.json", "slow", "300"),
        "test", true, false, null).stdout();

    assertTrue(answer.contains("no answer within 300 ms"), answer);
  }

  @Test
  void anUnknownServerIsNotFound() {
    assertThrows(NoSuchElementException.class,
        () -> profiles.testMcpServer(HOST, "c1", "ops", "ghost"));
  }
}
