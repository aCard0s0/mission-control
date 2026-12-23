package missioncontrol.framework;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The NDJSON envelope of a session backup — the part of
 * {@link AgentProfiles#exportSessions} that is the same whatever recorded the sessions.
 *
 * <p>The stream brackets itself so its reader can tell a complete backup from a cut one: a first
 * line saying how many sessions to expect, one line per session, and a last line that is
 * {@code "type":"end"} only if every session was read. A failure part-way cannot change a status
 * that has already been sent, so it is written as a {@code "type":"error"} line instead and no
 * end follows.
 */
public final class SessionExport {

  private static final Logger log = LoggerFactory.getLogger(SessionExport.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int MAX_ERROR = 300;

  private SessionExport() {}

  /** Hands every session of one profile to {@code sink}, each as one line of JSON. */
  public interface Source {
    void forEach(String profileName, Sink sink) throws IOException;
  }

  public interface Sink {
    void accept(String sessionJson) throws IOException;
  }

  /**
   * @param expected profile → session count, taken before the first byte is written so that an
   *     unreachable container is still an ordinary error response
   */
  public static void write(
      OutputStream out, String containerId, Map<String, Integer> expected, Source source)
      throws IOException {
    int promised = expected.values().stream().mapToInt(Integer::intValue).sum();
    writeLine(out, JSON.writeValueAsString(Map.of(
        "type", "export",
        "exportedAt", Instant.now().toString(),
        "profiles", expected,
        "sessions", promised)));
    // counted where each line is written, not returned per profile: a profile that fails on
    // its third page has still written two, and the error line has to say so
    int[] written = {0};
    try {
      for (String profileName : expected.keySet()) {
        source.forEach(profileName, line -> {
          writeLine(out, line);
          written[0]++;
        });
      }
    } catch (RuntimeException e) {
      log.warn("session export from {} stopped after {} of {} sessions: {}",
          containerId.substring(0, Math.min(12, containerId.length())), written[0], promised,
          e.getMessage());
      writeLine(out, JSON.writeValueAsString(Map.of(
          "type", "error",
          "error", briefly(e.getMessage()),
          "sessions", written[0])));
      return;
    }
    writeLine(out, JSON.writeValueAsString(Map.of(
        "type", "end", "sessions", written[0], "complete", true)));
  }

  /** A failure's first line, capped — the server's {@code ApiErrors.brief}, which a library cannot see. */
  private static String briefly(String message) {
    String line = message == null ? ""
        : message.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("");
    if (line.isEmpty()) return "request failed";
    return line.length() > MAX_ERROR ? line.substring(0, MAX_ERROR) : line;
  }

  private static void writeLine(OutputStream out, String line) throws IOException {
    out.write(line.getBytes(StandardCharsets.UTF_8));
    out.write('\n');
    out.flush();   // a page at a time reaches the client, so a long export shows progress
  }
}
