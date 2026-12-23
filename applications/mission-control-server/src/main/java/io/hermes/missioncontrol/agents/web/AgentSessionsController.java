package io.hermes.missioncontrol.agents.web;

import io.hermes.missioncontrol.agents.HermesProfiles;
import io.hermes.missioncontrol.agents.api.SessionPageDto;
import io.hermes.missioncontrol.docker.ContainerIds;
import io.hermes.missioncontrol.docker.DockerHostRef;
import io.hermes.missioncontrol.hosts.HostService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** An agent's recorded conversations, read from its own SQLite store. */
@RestController
@RequestMapping("/api/agents/{hostId}/{containerId}/{name}/sessions")
class AgentSessionsController {

  private final HermesProfiles profiles;
  private final HostService hosts;

  AgentSessionsController(HermesProfiles profiles, HostService hosts) {
    this.profiles = profiles;
    this.hosts = hosts;
  }

  /** Newest first. The defaults are what the route returned before it could be paged. */
  @GetMapping
  public SessionPageDto list(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @RequestParam(defaultValue = "200") int limit,
      @RequestParam(defaultValue = "0") int offset) {
    return profiles.listSessions(hosts.requireConnected(hostId), containerId, name, limit, offset);
  }

  /** Every session of this profile as one NDJSON download — see {@link #stream}. */
  @GetMapping("/export")
  public void export(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      HttpServletResponse response) throws IOException {
    stream(profiles, hosts.requireConnected(hostId), containerId, name, response);
  }

  /**
   * Writes an export straight onto the response, for one profile or — with a null name — for
   * every profile in the container.
   *
   * <p>On the request thread rather than as a {@code StreamingResponseBody}: that would hand
   * the write to the async executor, whose request timeout is shorter than a long history
   * takes to read. The counts are taken first, while the status can still say what went
   * wrong; once a byte is written the stream reports its own failure in its last line.
   */
  static void stream(HermesProfiles profiles, DockerHostRef host, String containerId,
      String profileName, HttpServletResponse response) throws IOException {
    Map<String, Integer> expected = profiles.sessionCounts(host, containerId, profileName);
    String file = "sessions-" + ContainerIds.shortId(containerId) + "-"
        + (profileName == null ? "all" : profileName) + ".ndjson";
    response.setContentType("application/x-ndjson");
    response.setCharacterEncoding("UTF-8");
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
        "attachment; filename=\"" + file.replaceAll("[^A-Za-z0-9._-]", "_") + "\"");
    profiles.exportSessions(host, containerId, expected, response.getOutputStream());
  }

  @GetMapping(value = "/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
  public String messages(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String sessionId) {
    // already a JSON array string emitted by the in-container query
    return profiles.readSessionMessages(
        hosts.requireConnected(hostId), containerId, name, sessionId);
  }

  @DeleteMapping("/{sessionId}")
  public void delete(
      @PathVariable String hostId,
      @PathVariable String containerId,
      @PathVariable String name,
      @PathVariable String sessionId) {
    profiles.deleteSession(hosts.requireConnected(hostId), containerId, name, sessionId);
  }
}
