package missioncontrol.agents.api;

import java.util.List;

/**
 * One headless run of an agent.
 *
 * @param prompt     the start of it, to tell runs apart
 * @param endedAt    epoch millis; null while it goes on, and for one that was interrupted
 * @param turns      null when the agent did not get as far as answering, like the four below it
 * @param result     the agent's last message. Untrusted text; null in a listing
 * @param sessionId  the conversation, among the agent's sessions
 * @param denials    what it wanted to do and was not allowed to
 * @param error      why the status is {@code error} or {@code timed_out}
 */
public record RunDto(
    String runId,
    Status status,
    long createdAt,
    Long startedAt,
    Long endedAt,
    int timeoutSeconds,
    String prompt,
    String model,
    String effort,
    String permissionMode,
    List<String> allowedTools,
    List<String> disallowedTools,
    Integer exitCode,
    Integer turns,
    String result,
    boolean resultTruncated,
    String sessionId,
    List<Denial> denials,
    String error) {

  public enum Status {
    queued, running, ok, error, timed_out, cancelled;

    public boolean ended() {
      return this != queued && this != running;
    }
  }

  /** @param input what the tool was to be called with, as JSON; null in a listing */
  public record Denial(String tool, String input) {}
}
