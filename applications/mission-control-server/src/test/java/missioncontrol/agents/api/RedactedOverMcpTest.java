package missioncontrol.agents.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.yaml.snakeyaml.Yaml;

/**
 * A profile's {@code config.yaml} never rides back through the MCP gateway with a secret in it,
 * whatever record the profile is returned inside.
 */
class RedactedOverMcpTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String MARK = RedactedOverMcp.PLACEHOLDER;

  private static final String YAML = """
      # a stock file is mostly comments like this one
      model:
        default: claude-sonnet   # inline note
        api_key: sk-model-0123456789
        base_url: https://user:hunter2@llm.example/v1
        max_tokens: 4096
      mcp_servers:
        github:
          url: https://mcp.example/sse
          headers:
            Authorization: Bearer ghp_0123456789abcdef
            X-Org: acme
          enabled: true
        local:
          command: npx
          args: [-y, some-server]
          env:
            API_KEY: sk-env-0123456789
            FROM_ENV: ${GITHUB_TOKEN}
            PORT: 8080
      platforms:
        slack:
          bot_token: xoxb-0123456789
          signing_secret: slack-signing-0123
          channel: "#ops"
        webhook:
          routes:
            - name: grafana
              secret: hmac-0123456789
      api_keys:
        - key-one-0123456789
        - key-two-0123456789
      """;

  private static final List<String> SECRETS = List.of("sk-model-0123456789", "hunter2",
      "ghp_0123456789abcdef", "acme", "sk-env-0123456789", "xoxb-0123456789", "slack-signing-0123",
      "hmac-0123456789", "key-one-0123456789", "key-two-0123456789");

  private static final AgentProfileDto PROFILE = new AgentProfileDto(
      "id", "c1", "default", "role", "running", "anthropic", "model", "…abcd", "/work", "soul",
      "memory", YAML, List.of(), List.of(), List.of(), null, 0L);

  @AfterEach
  void clear() {
    RequestContextHolder.resetRequestAttributes();
  }

  @Test
  void theDashboardStillGetsTheDocumentItEditsByteForByte() {
    // the config editor writes back what it was given: a masked value would be saved
    request(new MockHttpServletRequest());

    assertEquals(YAML, JSON.valueToTree(PROFILE).path("configYaml").asText());
  }

  @Test
  void outsideARequestTheValueIsWrittenAsItIs() {
    // a background job serializing a profile has no request to ask, and must not fail for it
    assertEquals(YAML, JSON.valueToTree(PROFILE).path("configYaml").asText());
  }

  @Test
  void throughTheGatewayNoSecretSurvivesWhereverItSits() {
    request(viaMcp());

    String config = JSON.valueToTree(PROFILE).path("configYaml").asText();

    // a model key, credentials inside a URL, every header and env value, platform tokens, a
    // route's signing secret, and a list of keys
    for (String secret : SECRETS) assertFalse(config.contains(secret), secret + " in:\n" + config);
    assertTrue(config.contains(MARK), config);
  }

  @Test
  void whatIsNotASecretIsStillThereToBeRead() {
    // redacting everything would be safe and useless: the point is that an agent can see how
    // the profile is set up
    Map<String, Object> config = new Yaml().load(RedactedOverMcp.redact(YAML));

    Map<?, ?> model = (Map<?, ?>) config.get("model");
    assertEquals("claude-sonnet", model.get("default"));
    assertEquals(4096, model.get("max_tokens"), "a number under a key ending in tokens is no token");
    assertEquals("https://" + MARK + "@llm.example/v1", model.get("base_url"));

    Map<?, ?> servers = (Map<?, ?>) config.get("mcp_servers");
    Map<?, ?> github = (Map<?, ?>) servers.get("github");
    assertEquals("https://mcp.example/sse", github.get("url"));
    assertEquals(true, github.get("enabled"));
    // the names stay, so it is plain which headers and variables are set
    assertEquals(Map.of("Authorization", MARK, "X-Org", MARK), github.get("headers"));

    Map<?, ?> local = (Map<?, ?>) servers.get("local");
    assertEquals(List.of("-y", "some-server"), local.get("args"));
    Map<?, ?> env = (Map<?, ?>) local.get("env");
    // a ${NAME} reference is a pointer, not the secret, and is what tells the agent where it lives
    assertEquals("${GITHUB_TOKEN}", env.get("FROM_ENV"));
    assertEquals(8080, env.get("PORT"));

    Map<?, ?> slack = (Map<?, ?>) ((Map<?, ?>) config.get("platforms")).get("slack");
    assertEquals("#ops", slack.get("channel"));
  }

  @Test
  void aKeyInAKnownFormatIsASecretUnderAnyName() {
    // assembled, so that a scanner does not take this file for a leak
    String body = "a1B2".repeat(12);
    for (String value : List.of("sk-" + body, "sk-proj-" + body, "sk-ant-api03-" + body,
        "ghp_" + body, "github_pat_" + body, "glpat-" + body, "xoxb-" + body, "AKIA" + "A1".repeat(8),
        "AIza" + body, "hf_" + body, "1234567890:" + "a".repeat(35), "eyJ" + body + ".eyJ" + body + ".s",
        "-----BEGIN RSA " + "PRIVATE KEY-----\nabc", "postgres://app:hunter2@db/x", "Bearer " + body)) {
      assertTrue(RedactedOverMcp.looksSecret("NOTES", value), value);
    }
    for (String key : List.of("OPENAI_API_KEY", "FAL_KEY", "DB_PASSWORD", "GITHUB_TOKEN", "CLIENT_SECRET")) {
      assertTrue(RedactedOverMcp.looksSecret(key, "anything"), key);
    }
  }

  @Test
  void anOrdinaryValueIsNotTakenForASecret() {
    for (String value : List.of("#ops", "-1001234567890", "https://llm.example/v1", "claude-sonnet",
        "task-runner-for-the-nightly-build", "${OPENAI_API_KEY}", "")) {
      assertFalse(RedactedOverMcp.looksSecret("TELEGRAM_HOME_CHANNEL", value), value);
    }
    // a reference names where the secret is, and an empty value is nothing to hide
    assertFalse(RedactedOverMcp.looksSecret("OPENAI_API_KEY", "${OPENAI_API_KEY}"));
    assertFalse(RedactedOverMcp.looksSecret("OPENAI_API_KEY", " "));
  }

  @Test
  void theCommentsAreGoneBecauseTheyAreWhatOverflowsAToolResult() {
    String stock = "# " + "x".repeat(200) + "\n".repeat(2);
    String config = RedactedOverMcp.redact(stock.repeat(600) + "model:\n  default: m\n");

    assertEquals("model:\n  default: m\n", config);
  }

  @Test
  void aFileThatDoesNotParseAsAMappingIsWithheldRatherThanPassedThrough() {
    // what cannot be understood cannot be shown to be free of secrets
    request(viaMcp());

    for (String broken : List.of("key: [unclosed\napi_key: sk-0123456789", "- just\n- a list", "plain text", "")) {
      AgentProfileDto profile = new AgentProfileDto("id", "c1", "default", "role", "running",
          "anthropic", "model", "…abcd", "/work", "soul", "memory", broken, List.of(), List.of(),
          List.of(), null, 0L);
      assertTrue(JSON.valueToTree(profile).get("configYaml").isNull(), broken);
      assertNull(RedactedOverMcp.redact(broken), broken);
    }
  }

  @Test
  void aProfileNestedInAnotherAnswerIsCoveredToo() throws Exception {
    // the deploy routes return a profile inside a wrapper, and a list of them is the listing;
    // a rule applied per controller would have to be remembered for each
    request(viaMcp());

    String out = JSON.writeValueAsString(Map.of("deployed", List.of(Map.of("profile", PROFILE))));

    for (String secret : SECRETS) assertFalse(out.contains(secret), secret);
    JsonNode profile = JSON.readTree(out).at("/deployed/0/profile");
    assertEquals("default", profile.path("name").asText());
    assertEquals("soul", profile.path("soul").asText());
  }

  private static MockHttpServletRequest viaMcp() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader(RedactedOverMcp.HEADER, "1");
    return request;
  }

  private static void request(MockHttpServletRequest request) {
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
  }
}
