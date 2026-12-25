package missioncontrol.framework;

import java.util.List;
import java.util.UUID;
import missioncontrol.agents.api.RunDto;
import missioncontrol.agents.api.RunRequest;
import missioncontrol.agents.api.RunSettingsDto;

/**
 * Agents run without anybody at a terminal: one prompt, one answer.
 *
 * <p>A run lives in the container, and so does what is known about it. It goes on when the
 * caller goes away and when Mission Control restarts, and ends with the container. Runs of one
 * agent take turns.
 */
public interface AgentRuns {

  int DEFAULT_TIMEOUT_SECONDS = 30 * 60;
  int MAX_TIMEOUT_SECONDS = 6 * 60 * 60;

  /** What {@link #widens} is called when it is refused. */
  String WIDENING = "letting an agent do more than its saved settings allow";

  static String newRunId() {
    return UUID.randomUUID().toString();
  }

  /** Refuses what {@link #start} would, without an agent to ask: an
   *  {@link IllegalArgumentException} for a value this framework does not know. */
  void check(RunRequest request);

  /**
   * Whether the request lets the agent do more by itself than its saved settings do.
   *
   * @param saved what {@link #settings} answers for that agent
   */
  boolean widens(RunRequest request, RunSettingsDto saved);

  /**
   * Queues a run and answers at once.
   *
   * @param runId from {@link #newRunId}. Asked for a second time, the run already known by it is
   *              answered and nothing is started, so a caller that lost the answer may repeat it
   */
  RunDto start(DockerHostRef host, String containerId, String name, String runId, RunRequest request);

  /** Newest first, without the text of their results. */
  List<RunDto> list(DockerHostRef host, String containerId, String name, int limit);

  RunDto get(DockerHostRef host, String containerId, String name, String runId);

  /** Asks for the end of a run, and answers it as it is now. One that has ended is left alone. */
  RunDto cancel(DockerHostRef host, String containerId, String name, String runId);

  RunSettingsDto settings(DockerHostRef host, String containerId, String name);

  /** Changes what is not null; an empty text or list clears it. */
  RunSettingsDto saveSettings(
      DockerHostRef host, String containerId, String name, RunSettingsDto settings);
}
