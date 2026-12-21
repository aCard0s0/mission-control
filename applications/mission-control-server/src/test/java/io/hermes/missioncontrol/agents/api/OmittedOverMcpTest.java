package io.hermes.missioncontrol.agents.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/**
 * A profile's raw {@code config.yaml} never rides back through the MCP gateway, whatever record
 * the profile is returned inside.
 */
class OmittedOverMcpTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String YAML =
      "mcp_servers:\n  x:\n    headers:\n      Authorization: Bearer s3cret\n";

  private static final AgentProfileDto PROFILE = new AgentProfileDto(
      "id", "c1", "default", "role", "running", "anthropic", "model", "…abcd", "/work", "soul",
      "memory", YAML, List.of(), List.of(), List.of(), null, 0L);

  @AfterEach
  void clear() {
    RequestContextHolder.resetRequestAttributes();
  }

  @Test
  void theDashboardStillGetsTheDocumentItEdits() {
    // the config editor writes back what it was given: a masked or missing value would be saved
    request(new MockHttpServletRequest());

    assertEquals(YAML, JSON.valueToTree(PROFILE).path("configYaml").asText());
  }

  @Test
  void throughTheGatewayTheConfigIsNullButTheRestOfTheProfileIsThere() {
    request(viaMcp());

    JsonNode profile = JSON.valueToTree(PROFILE);

    // the key stays so the shape an agent reads does not change with the route it came by
    assertTrue(profile.has("configYaml") && profile.get("configYaml").isNull(), profile.toString());
    assertEquals("default", profile.path("name").asText());
    assertEquals("soul", profile.path("soul").asText());
  }

  @Test
  void aProfileNestedInAnotherAnswerIsCoveredToo() throws Exception {
    // the deploy routes return a profile inside a wrapper, and a list of them is the listing;
    // a rule applied per controller would have to be remembered for each
    request(viaMcp());

    String out = JSON.writeValueAsString(Map.of("deployed", List.of(Map.of("profile", PROFILE))));

    assertTrue(out.contains("\"configYaml\":null"), out);
    assertFalse(out.contains("s3cret"), out);
  }

  @Test
  void outsideARequestTheValueIsWrittenAsItIs() {
    // a background job serializing a profile has no request to ask, and must not fail for it
    assertEquals(YAML, JSON.valueToTree(PROFILE).path("configYaml").asText());
  }

  private static MockHttpServletRequest viaMcp() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader(OmittedOverMcp.HEADER, "1");
    return request;
  }

  private static void request(MockHttpServletRequest request) {
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
  }
}
