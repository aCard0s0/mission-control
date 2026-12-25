package missioncontrol.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Consumer;
import missioncontrol.agents.api.RunDto;
import missioncontrol.agents.api.RunDto.Status;
import missioncontrol.agents.api.RunRequest;
import missioncontrol.agents.api.RunSettingsDto;
import missioncontrol.framework.AgentRuns;
import missioncontrol.framework.DockerHostRef;

/** Agents whose runs end when a test says so. It keeps an id once, as the interface promises. */
public final class FakeRuns implements AgentRuns {

  /** Agents there are; anything else is a 404. */
  public final Set<String> agents;
  /** {@code container/agent} of every run really launched, in order. */
  public final List<String> launched = new ArrayList<>();
  /** Thrown by every call until it is null again: a daemon that is down. */
  public RuntimeException down;
  /** Thrown once, after the next launch: an answer that got lost. */
  public RuntimeException lost;

  private final Map<String, RunDto> runs = new LinkedHashMap<>();
  private final Map<String, String> agentOf = new LinkedHashMap<>();

  public FakeRuns(String... agents) {
    this.agents = Set.of(agents);
  }

  private void reach(String name) {
    if (down != null) throw down;
    if (!agents.contains(name)) throw new NoSuchElementException("unknown agent profile: " + name);
  }

  private static RunDto run(String id, Status status, String result, String error) {
    return new RunDto(id, status, 1, 1L, null, 1800, "", null, null, "dontAsk", List.of(), List.of(),
        null, null, result, false, null, List.of(), error);
  }

  /** Ends whatever this agent is running. */
  public void end(String agent, Status status) {
    Consumer<String> end = id -> runs.put(id, run(id, status, "result of " + agent,
        status == Status.ok ? null : "it broke"));
    agentOf.entrySet().stream().filter(e -> e.getValue().equals(agent)).map(Map.Entry::getKey)
        .filter(id -> !runs.get(id).status().ended()).toList().forEach(end);
  }

  public boolean running(String agent) {
    return agentOf.entrySet().stream()
        .anyMatch(e -> e.getValue().equals(agent) && !runs.get(e.getKey()).status().ended());
  }

  @Override
  public void check(RunRequest request) {
    if ("bypassPermissions".equals(request.permissionMode())) {
      throw new IllegalArgumentException("permissionMode must be one of …");
    }
  }

  @Override
  public boolean widens(RunRequest request, RunSettingsDto saved) {
    return request.allowedTools() != null && !request.allowedTools().isEmpty();
  }

  @Override
  public RunDto start(DockerHostRef host, String containerId, String name, String runId, RunRequest request) {
    reach(name);
    if (!runs.containsKey(runId)) {
      launched.add(containerId + "/" + name);
      runs.put(runId, run(runId, Status.queued, null, null));
      agentOf.put(runId, name);
    }
    if (lost != null) {
      RuntimeException thrown = lost;
      lost = null;
      throw thrown;
    }
    return runs.get(runId);
  }

  @Override
  public List<RunDto> list(DockerHostRef host, String containerId, String name, int limit) {
    reach(name);
    return runs.values().stream().filter(run -> agentOf.get(run.runId()).equals(name)).limit(limit).toList();
  }

  @Override
  public RunDto get(DockerHostRef host, String containerId, String name, String runId) {
    reach(name);
    if (!runs.containsKey(runId)) throw new NoSuchElementException("unknown run: " + runId);
    return runs.get(runId);
  }

  @Override
  public RunDto cancel(DockerHostRef host, String containerId, String name, String runId) {
    RunDto run = get(host, containerId, name, runId);
    end(name, Status.cancelled);
    return run;
  }

  @Override
  public RunSettingsDto settings(DockerHostRef host, String containerId, String name) {
    reach(name);
    return new RunSettingsDto(null, null, List.of(), List.of());
  }

  @Override
  public RunSettingsDto saveSettings(DockerHostRef host, String containerId, String name, RunSettingsDto settings) {
    reach(name);
    return settings;
  }
}
