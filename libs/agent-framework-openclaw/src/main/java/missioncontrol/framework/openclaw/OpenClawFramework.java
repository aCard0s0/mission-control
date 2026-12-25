package missioncontrol.framework.openclaw;

import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.Presentation;
import missioncontrol.framework.RuntimeSpec;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * OpenClaw, as the server sees it. Checked against the official image at release 2026.12.18.
 *
 * <p>The image contract: it runs as {@code node}, keeps all state under
 * {@code /home/node/.openclaw} (which the image ships owned by {@code node}, so a fresh named
 * volume mounted there inherits that), and its entrypoint execs whatever argv it is given.
 *
 * <p>What this library does not do yet is said by {@link #capabilities}: scheduled jobs,
 * webhooks, the credential page, sessions, pause and cloning are not offered for an OpenClaw
 * agent, and the server answers 501 for them.
 */
@Component
public class OpenClawFramework implements AgentFramework {

  public static final String ID = "openclaw";

  static final String GATEWAY_TOKEN = "OPENCLAW_GATEWAY_TOKEN";

  private static final RuntimeSpec RUNTIME = new RuntimeSpec(
      // the Docker Hub mirror of ghcr.io/openclaw/openclaw — the registry tag lookup reads the Hub
      "openclaw/openclaw",
      OpenClawPaths.STATE_DIR,
      OpenClawContainer.USER,
      // --allow-unconfigured: a fresh volume has no gateway.mode yet, and the gateway refuses to
      // start without one. --bind lan: reachable on the container's networks, which is what a
      // published port or the managed MCP network needs; a non-loopback bind requires the token
      // that deployEnvironment mints.
      List.of("node", "openclaw.mjs", "gateway", "--allow-unconfigured", "--bind", "lan",
          "--port", "18789"),
      // the image's install tree
      List.of("/app"),
      // OpenClaw confines nothing to a write-safe root
      null,
      // prints "OpenClaw 2026.12.18 (1cb8445)"; the second word is the release
      List.of("sh", "-c", "openclaw --version 2>/dev/null | awk '{print $2}'"));

  /** The image's own HEALTHCHECK, polled until it passes: the gateway takes ~10s to come up. */
  private static final String READINESS = """
      tries=0
      until node /app/dist/docker-healthcheck.js >/dev/null 2>&1; do
        tries=$((tries + 1))
        if [ "$tries" -ge 30 ]; then
          echo "OpenClaw gateway did not become healthy" >&2
          exit 1
        fi
        sleep 1
      done
      """;

  private final OpenClawProfiles profiles;
  private final SecureRandom random = new SecureRandom();

  OpenClawFramework(OpenClawProfiles profiles) {
    this.profiles = profiles;
  }

  @Override public String id() { return ID; }

  @Override public String label() { return "OpenClaw"; }

  @Override public RuntimeSpec runtime() { return RUNTIME; }

  /** One {@code agents add} per seed profile; {@code main} needs none, the gateway creates it. */
  @Override
  public List<List<String>> bootstrapCommands(List<String> seedProfiles) {
    List<List<String>> commands = new ArrayList<>();
    for (String profile : seedProfiles) {
      commands.add(OpenClawProfiles.addAgentCommand(profile));
    }
    return commands;
  }

  /** A gateway token of the dashboard's making, unless the operator supplies their own. */
  @Override
  public Map<String, String> deployEnvironment() {
    byte[] token = new byte[32];
    random.nextBytes(token);
    return Map.of(GATEWAY_TOKEN, HexFormat.of().formatHex(token));
  }

  @Override
  public List<String> readinessCommand(List<String> seedProfiles) {
    return List.of("sh", "-c", READINESS);
  }

  @Override public AgentProfiles profiles() { return profiles; }

  @Override
  public Set<Capability> capabilities() {
    return EnumSet.of(Capability.SKILLS, Capability.MCP, Capability.LOGS);
  }

  /** No session command: the shell opens plain, and the operator picks the CLI entry point. */
  @Override
  public Presentation presentation() {
    return new Presentation(
        null, null, "SOUL.md", "MEMORY.md", "openclaw.json", false, List.of(), false,
        null, OpenClawPaths.LOG_DIR);
  }
}
