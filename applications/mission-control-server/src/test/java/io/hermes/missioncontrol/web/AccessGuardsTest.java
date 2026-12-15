package io.hermes.missioncontrol.web;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The parts of the two guards that are configuration. That they are installed, and on what, is
 * {@code HttpSurfaceTest}'s job.
 */
class AccessGuardsTest {

  @Test
  void aMissingOrWeakTokenStopsTheServerFromStarting() {
    for (String weak : List.of("", "short", "x".repeat(31), "spaces are not header safe ".repeat(3))) {
      assertThrows(IllegalStateException.class, () -> new AccessToken(weak), "'" + weak + "'");
    }
    assertDoesNotThrow(() -> new AccessToken("a1B2_-".repeat(6)));
  }

  @Test
  void theHostListIsTheNamesInTheCorsListWhateverTheirPort() throws Exception {
    List<String> origins = List.of(
        "https://mc.tail.ts.net", " http://192.168.1.5:8080", "http://*.lan:[8080,9000]", "http://[fd00::1]:80");

    for (String host : List.of("mc.tail.ts.net", "MC.tail.ts.net", "192.168.1.5", "box.lan",
        "[fd00::1]", "localhost", "127.0.0.1", "[::1]")) {
      assertEquals(200, statusFor(origins, host), host);
    }
    for (String host : List.of("evil.example", "mc.tail.ts.net.evil.example", "tail.ts.net",
        "localhost.evil.example", "host.docker.internal", "")) {
      assertEquals(403, statusFor(origins, host), host);
    }
  }

  private static int statusFor(List<String> origins, String host) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
    request.setServerName(host);
    MockHttpServletResponse response = new MockHttpServletResponse();
    new HostGuard(origins).doFilter(request, response, new MockFilterChain());
    return response.getStatus();
  }
}
