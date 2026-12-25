package missioncontrol.framework;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One agent framework Mission Control can deploy and manage — Hermes, OpenClaw, Claude Code, the
 * next one.
 *
 * <p>The server is written against this and never names a framework. A library contributes one
 * bean of this type; the server finds a container's framework by the {@code mc.framework} label
 * it wrote at deploy time and routes every agent operation to it.
 *
 * <p>"Profile" is the server's word for one agent inside a container, whatever the framework
 * calls it. Every framework has a {@code default} one that the image itself creates.
 */
public interface AgentFramework {

  /** Stable, lowercase, label-safe — it is written onto containers and into volume names. */
  String id();

  /** The name an operator reads. */
  String label();

  RuntimeSpec runtime();

  /**
   * Commands run to completion, in order, in one-shot containers over the new data volume
   * before the gateway starts — so seeding never races a running gateway.
   */
  List<List<String>> bootstrapCommands(List<String> seedProfiles);

  /** Variables a new container needs that the operator did not supply, e.g. a minted token. */
  default Map<String, String> deployEnvironment() {
    return Map.of();
  }

  /**
   * An argv that exits zero once the container is ready to be called deployed, and non-zero
   * with the reason on stderr when it will not be. Run as {@link RuntimeSpec#execUser}.
   */
  List<String> readinessCommand(List<String> seedProfiles);

  AgentProfiles profiles();

  /**
   * Null when the framework has no such surface; {@link #capabilities} says so to the UI. One
   * that can only take the keys a blueprint carries returns a setup and leaves
   * {@link Capability#SETUP} out: the page needs the whole report, the blueprint only the write.
   */
  default AgentSetup setup() {
    return null;
  }

  default AgentCron cron() {
    return null;
  }

  default AgentWebhooks webhooks() {
    return null;
  }

  default AgentFiles files() {
    return null;
  }

  default AgentRuns runs() {
    return null;
  }

  /** What the UI may offer for this framework's agents — see {@link Capability}. */
  Set<Capability> capabilities();

  /** How the UI names and asks for what every framework has — see {@link Presentation}. */
  Presentation presentation();

  /** The optional surfaces. A profile's identity, documents and model are not optional. */
  enum Capability {
    SETUP, CRON, WEBHOOKS, SKILLS, MCP, SESSIONS, SESSION_DELETE, PAUSE, LOGS, CLONE,
    /** Side tasks can run on a model of their own — {@link ProfileSpec#auxiliary}. */
    AUXILIARY_MODEL,
    /** The folder its agents share can be read and changed — {@link AgentFiles}. */
    FILES,
    /** An agent can be given a prompt to work on by itself — {@link AgentRuns}. */
    RUNS
  }
}
