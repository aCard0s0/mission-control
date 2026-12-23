package missioncontrol.docker;

import missioncontrol.framework.DockerHostRef;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * A stats stream asked of a daemon that no longer has the container, over a real socket.
 *
 * <p>This is the removal race as it was seen in production: Mission Control removes a
 * container, a dashboard that has not refreshed its listing asks for that id's stats once more,
 * and the reopened stream is answered {@code 404 No such container}. docker-java delivers that
 * to the callback asynchronously, and its default handler logs it at ERROR — an error line for
 * the daemon agreeing that the container we deleted is deleted.
 *
 * <p>Over the wire rather than with a mocked client because the line came from inside the
 * library: only the real transport calls {@code onError} the way production does.
 */
class ContainerStatsStreamsWireTest {

  private HttpServer daemon;
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
  private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

  @BeforeEach
  void startDaemon() throws Exception {
    daemon = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    daemon.createContext("/", exchange -> {
      byte[] body = "{\"message\":\"No such container: 8fa94e2c92e5\"}"
          .getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(404, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    daemon.start();
    appender.start();
    root.addAppender(appender);
    // debug is where the handled case is reported, and its line is this test's signal
    ((Logger) LoggerFactory.getLogger(ContainerStatsStreams.class)).setLevel(Level.DEBUG);
  }

  @AfterEach
  void stopDaemon() {
    root.detachAppender(appender);
    ((Logger) LoggerFactory.getLogger(ContainerStatsStreams.class)).setLevel(null);
    daemon.stop(0);
  }

  private long goneLines() {
    return List.copyOf(appender.list).stream()
        .filter(event -> event.getFormattedMessage().contains("the container is gone"))
        .count();
  }

  @Test
  void aStreamForARemovedContainerEndsWithoutAnErrorLine() throws Exception {
    DockerHostRef host =
        new DockerHostRef("dh-local", "tcp://127.0.0.1:" + daemon.getAddress().getPort());
    ContainerStatsStreams subject = new ContainerStatsStreams(new DockerClients());
    try {
      assertTrue(subject.samples(host, List.of("8fa94e2c92e5")).isEmpty());

      // the 404 arrives on the transport's thread, and the line it produces is the last thing
      // the callback does — so waiting for that line is waiting for the callback to be done
      long deadline = System.currentTimeMillis() + 5_000;
      while (goneLines() == 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(1, goneLines(), "the 404 never reached the callback as a missing container");
    } finally {
      subject.stopReaper();
    }

    List<String> errors = appender.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .map(event -> event.getLoggerName() + ": " + event.getFormattedMessage())
        .toList();
    assertEquals(List.of(), errors, "a container we removed was logged as a failure");
  }
}
