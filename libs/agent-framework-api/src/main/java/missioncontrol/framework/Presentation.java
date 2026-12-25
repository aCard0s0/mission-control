package missioncontrol.framework;

import java.util.List;

/**
 * What the dashboard has to say or ask differently for one framework's agents.
 *
 * <p>Served as it is by {@code GET /api/frameworks}, so the frontend never keeps a table of its
 * own keyed by framework id. {@link AgentFramework.Capability} says which surfaces exist; this
 * is about the ones every framework has under a different name.
 *
 * @param defaultSession what an operator types in the container's shell to talk to the
 *                       {@code default} agent; null opens a plain shell
 * @param namedSession   the same for any other agent, with {@link #NAME} where its name goes
 * @param soulFile       the file behind an agent's soul
 * @param memoryFile     the file behind its memory
 * @param configFile     the file behind its config
 * @param configEditable whether that config may be written back whole
 * @param providers      the model provider keys an agent can run on; empty means any
 * @param keyOptional    whether an agent can be created without its provider's API key, because
 *                       the framework has a login of its own
 * @param signIn         what an operator types to sign one agent in, with {@link #NAME} where its
 *                       name goes; null when agents have no login of their own
 * @param logs           where an agent's log lines come from, with {@link #NAME} likewise
 */
public record Presentation(
    String defaultSession,
    String namedSession,
    String soulFile,
    String memoryFile,
    String configFile,
    boolean configEditable,
    List<String> providers,
    boolean keyOptional,
    String signIn,
    String logs) {

  /** Stands for the agent's name in {@link #namedSession}, {@link #signIn} and {@link #logs}. */
  public static final String NAME = "{name}";
}
