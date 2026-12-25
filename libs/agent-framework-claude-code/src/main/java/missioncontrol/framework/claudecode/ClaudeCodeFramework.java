package missioncontrol.framework.claudecode;

import missioncontrol.framework.AgentFiles;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.AgentRuns;
import missioncontrol.framework.AgentSetup;
import missioncontrol.framework.Presentation;
import missioncontrol.framework.RuntimeSpec;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Claude Code, as the server sees it. Checked against release 2.1.357.
 *
 * <p>Anthropic publishes no image, so the one deployed is ours: {@code deploy/claude-code}, built
 * by {@code ./mc build claude-code}. It runs as {@code node}, keeps every agent below
 * {@code /data}, and stays up doing nothing — Claude Code has no gateway, so an agent works when
 * someone opens it from the terminal, or when {@link ClaudeCodeRuns} runs {@code claude -p}.
 *
 * <p>What this library does not do is said by {@link #capabilities}: webhooks, the credential
 * page, pause, cloning and deleting a session are not offered.
 */
@Component
public class ClaudeCodeFramework implements AgentFramework {

  public static final String ID = "claude-code";

  private static final RuntimeSpec RUNTIME = new RuntimeSpec(
      // localhost/ on purpose. The image is built, never published, and a bare name would send a
      // host that does not hold it to whoever registered that name on Docker Hub.
      "localhost/claude-code",
      ClaudeCodePaths.DATA_DIR,
      ClaudeCodeContainer.USER,
      List.of("sleep", "infinity"),
      // where the image installs node and claude
      List.of("/usr/local"),
      // Claude Code asks before it writes; it has no write-safe root
      null,
      // prints "2.1.357 (Claude Code)"; the first word is the release
      List.of("sh", "-c", "claude --version 2>/dev/null | awk '{print $1}'"));

  private static final String READINESS = """
      for dir in "$@"; do
        [ -w "$dir/settings.json" ] || { echo "agent is not writable: $dir" >&2; exit 1; }
      done
      claude --version >/dev/null 2>&1 || { echo "claude does not start" >&2; exit 1; }
      """;

  private final ClaudeCodeProfiles profiles;
  private final ClaudeCodeSetup setup;
  private final ClaudeCodeFiles files;
  private final ClaudeCodeRuns runs;

  ClaudeCodeFramework(ClaudeCodeProfiles profiles, ClaudeCodeSetup setup, ClaudeCodeFiles files,
      ClaudeCodeRuns runs) {
    this.profiles = profiles;
    this.setup = setup;
    this.files = files;
    this.runs = runs;
  }

  @Override public String id() { return ID; }

  @Override public String label() { return "Claude Code"; }

  @Override public RuntimeSpec runtime() { return RUNTIME; }

  /** {@code default} is seeded like any other: nothing in the image creates an agent. */
  @Override
  public List<List<String>> bootstrapCommands(List<String> seedProfiles) {
    return withDefault(seedProfiles).stream().map(ClaudeCodeProfiles::createCommand).toList();
  }

  @Override
  public List<String> readinessCommand(List<String> seedProfiles) {
    List<String> command = new ArrayList<>(List.of("sh", "-c", READINESS, "_"));
    withDefault(seedProfiles).forEach(name -> command.add(ClaudeCodePaths.configDir(name)));
    return command;
  }

  private static List<String> withDefault(List<String> seedProfiles) {
    List<String> names = new ArrayList<>(List.of(ClaudeCodePaths.DEFAULT_PROFILE));
    names.addAll(seedProfiles);
    return names;
  }

  @Override public AgentProfiles profiles() { return profiles; }

  /** Only so a blueprint's key can be written; see {@link ClaudeCodeSetup}. */
  @Override public AgentSetup setup() { return setup; }

  @Override public AgentFiles files() { return files; }

  @Override public AgentRuns runs() { return runs; }

  @Override
  public Set<Capability> capabilities() {
    return EnumSet.of(Capability.SKILLS, Capability.MCP, Capability.SESSIONS, Capability.LOGS,
        Capability.FILES, Capability.RUNS);
  }

  /** The key is optional: {@code /login} in the terminal, or a token given to the deploy. */
  @Override
  public Presentation presentation() {
    return new Presentation(
        "claude-agent " + ClaudeCodePaths.DEFAULT_PROFILE, "claude-agent " + Presentation.NAME,
        "CLAUDE.md", "MEMORY.md", "settings.json", false,
        List.of(ClaudeCodeProfiles.PROVIDER), true,
        "claude-agent " + Presentation.NAME + " auth login", "headless runs and schedules");
  }
}
