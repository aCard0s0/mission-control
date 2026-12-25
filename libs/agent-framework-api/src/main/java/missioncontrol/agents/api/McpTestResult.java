package missioncontrol.agents.api;

import java.util.List;

/**
 * Result of a single MCP server reachability probe.
 *
 * @param tools     how many tools the server offers
 * @param toolNames what they are called; empty when the framework reports only the count
 */
public record McpTestResult(
    String name,
    String status,
    int tools,
    List<String> toolNames,
    Long latencyMs,
    String error,
    long checkedAt) {

  /** A result without the names: a failure, or a framework that gives only a count. */
  public McpTestResult(
      String name, String status, int tools, Long latencyMs, String error, long checkedAt) {
    this(name, status, tools, List.of(), latencyMs, error, checkedAt);
  }
}
