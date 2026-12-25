package missioncontrol.agents;

import missioncontrol.framework.AgentProfiles;

import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.ResourceConflictException;
import missioncontrol.schedules.ScheduleEngine;
import java.util.List;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The agent writes that span both sides of the split this application lives on: what hermes
 * owns inside the container, and what the dashboard owns in SQLite.
 *
 * <p>Both operations here used to be two consecutive calls in a controller, which left the
 * order — the part that decides what a half-completed delete leaves behind — as an
 * implementation detail of the HTTP layer, reachable from nowhere else and assertable only
 * through MockMvc. The order is unchanged and is the same in both: the container write, then
 * the SQLite one.
 *
 * <p>That order is right because the two halves do not fail at the same rate. The container
 * write is a {@code docker exec} over a socket, with a timeout, against a container that can
 * stop mid-call and a CLI that can refuse what it was asked. The link write is one local
 * statement against a single-writer SQLite file. Running the fragile half first means the
 * common failure writes nothing at all, which is consistent and retryable; reversing it would
 * buy a benign rare failure at the cost of an inconsistent common one.
 *
 * <p>The rare failure — the link write failing after the container write landed — is handled
 * rather than ordered away, because ordering cannot reach it. Three things cover it, and all
 * three are needed:
 *
 * <ul>
 *   <li>the cleanup is {@linkplain #cleanUp retried once} before it is given up on, since a
 *       brief write lock on a single-writer database is the realistic cause
 *   <li>a given-up cleanup does not fail the request, because the container write has already
 *       landed and reporting failure would say otherwise — the precedent is
 *       {@code docker/ContainerUpdateService}, which makes the same trade for the rows that
 *       reference a replaced container
 *   <li>what is left behind is reachable afterwards: {@link AgentProfiles#delete} tolerates a
 *       profile that is already gone so the delete can simply be retried, and
 *       {@link CatalogLinkOverlay} drops a link whose entry is no longer on the profile, so
 *       the agents listing heals a stranded one on its next poll
 * </ul>
 *
 * <p>This is the {@code agents}-side counterpart of {@code mcp/McpServerDeletion} and
 * {@code docker/ContainerUpdateService}: one bean per protocol that spans two modules, so the
 * module that owns each half does not have to learn about the other.
 */
@Service
public class AgentLifecycle {

  private static final Logger log = LoggerFactory.getLogger(AgentLifecycle.class);

  /** Long enough for a competing SQLite write to finish, short enough to sit in a request. */
  private static final long RETRY_DELAY_MS = 200;

  private final AgentProfiles profiles;
  private final AgentMcpCatalogService mcpCatalog;
  private final RoutedRuns runs;
  private final ScheduleEngine schedules;

  public AgentLifecycle(AgentProfiles profiles, AgentMcpCatalogService mcpCatalog, RoutedRuns runs,
      ScheduleEngine schedules) {
    this.profiles = profiles;
    this.mcpCatalog = mcpCatalog;
    this.runs = runs;
    this.schedules = schedules;
  }

  /**
   * Removes the profile from the container, then every catalog link the dashboard held for it.
   *
   * <p>The links are dashboard-owned rows keyed by profile name; leaving them behind would
   * resurrect MCP entries on a later profile that happens to reuse the name.
   *
   * <p>Refused while the agent has a run in flight, which keeps its record in the very folder
   * this would remove, and while a schedule would start it again.
   */
  public void delete(DockerHostRef host, String containerId, String name) {
    // schedules are kept under the whole id, and Docker takes a name or a shortened one as well
    List<String> using = schedules.using(runs.fullId(host, containerId), name);
    if (!using.isEmpty()) {
      throw new ResourceConflictException("agent " + name + " is part of a schedule that has not ended: "
          + String.join(", ", using));
    }
    if (busy(host, containerId, name)) {
      throw new ResourceConflictException(
          "agent " + name + " has a run in flight — cancel it or let it end first");
    }
    profiles.delete(host, containerId, name);
    cleanUp("catalog links for agent " + name,
        () -> mcpCatalog.deleteAgentLinks(host, containerId, name));
  }

  /** One that is gone already has none, and deleting it again has to stay possible. */
  private boolean busy(DockerHostRef host, String containerId, String name) {
    try {
      return runs.busy(host, containerId, name);
    } catch (NoSuchElementException gone) {
      return false;
    }
  }

  /**
   * Permanently forgets one MCP entry: its definition in the profile's {@code config.yaml},
   * then its catalog link.
   *
   * <p>The link is dropped second, as in {@link #delete} and for the reason given there.
   * Dropping it first and then failing the profile write — the likelier of the two — would
   * also leave the entry in {@code config.yaml} with nothing recording where it came from.
   *
   * <p>The profile write's own read-back passes through {@link CatalogLinkOverlay}, which finds
   * the link stranded — its entry is gone from the config by then — and drops it. So on the
   * ordinary path the cleanup below has already happened and is a no-op. It stays for the path
   * the overlay deliberately will not act on: a profile whose {@code config.yaml} could not be
   * read reports no MCP entries, which the overlay cannot tell from a profile whose entries
   * were all removed, so it strands nothing rather than dropping everything.
   *
   * @return the profile as it stands afterwards
   */
  public AgentProfileDto removeMcpServer(
      DockerHostRef host, String containerId, String name, String serverName) {
    AgentProfileDto updated = profiles.removeMcpServer(host, containerId, name, serverName);
    cleanUp("catalog link " + serverName + " on agent " + name,
        () -> mcpCatalog.forgetLink(host, containerId, name, serverName));
    return updated;
  }

  /**
   * Runs a dashboard-side cleanup whose container-side half has already landed: once, then
   * once more, then logged and given up on rather than failing a request for work that
   * succeeded.
   */
  private void cleanUp(String what, Runnable cleanup) {
    try {
      cleanup.run();
      return;
    } catch (RuntimeException first) {
      try {
        Thread.sleep(RETRY_DELAY_MS);
        cleanup.run();
        return;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        log.error("interrupted while removing {}", what, first);
        return;
      } catch (RuntimeException retried) {
        log.error("the agent was updated but {} could not be removed — the agents listing "
            + "drops a stranded link on its next read, and a repeated delete is safe", what,
            retried);
      }
    }
  }
}
