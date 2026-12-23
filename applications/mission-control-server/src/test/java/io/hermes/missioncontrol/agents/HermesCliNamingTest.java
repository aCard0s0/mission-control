package io.hermes.missioncontrol.agents;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.hermes.missioncontrol.docker.DockerHostRef;
import io.hermes.missioncontrol.errors.UpstreamUnavailableException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * An upstream failure from a hermes subcommand says which subcommand and which profile.
 *
 * <p>Pinned because the message reaches both the log and the 503 body: it has to identify the
 * call, and it must not carry an argument, which is where a key being set would be.
 */
class HermesCliNamingTest {

  private static final DockerHostRef HOST = new DockerHostRef("dh-local", "unix:///sock");

  @Test
  void aTimedOutSubcommandIsNamedWithItsProfileAndNoneOfItsArguments() {
    HermesContainerFiles files = mock(HermesContainerFiles.class);
    when(files.exec(any(), anyString(), anyList(), anyBoolean())).thenThrow(
        new UpstreamUnavailableException("Hermes command timed out after 30s in 8fa94e2c92e5 on dh-local"));

    UpstreamUnavailableException failure = assertThrows(UpstreamUnavailableException.class,
        () -> new HermesCli(files).run(HOST, "8fa94e2c92e5", "research",
            List.of("config", "set", "OPENAI_API_KEY", "sk-not-for-the-log")));

    assertEquals("hermes config (profile research): "
        + "Hermes command timed out after 30s in 8fa94e2c92e5 on dh-local", failure.getMessage());
    assertFalse(failure.getMessage().contains("sk-not-for-the-log"));
  }
}
