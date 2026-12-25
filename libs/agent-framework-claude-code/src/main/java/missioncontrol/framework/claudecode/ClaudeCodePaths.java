package missioncontrol.framework.claudecode;

import missioncontrol.framework.ProfileSpec;
import java.util.regex.Pattern;

/**
 * Container-side paths of a Claude Code agent, and the one rule that stops a URL-sourced name
 * from reaching a path or an argv unchecked.
 *
 * <p>An agent is a {@code CLAUDE_CONFIG_DIR}: its own settings, login, skills, MCP servers and
 * history. {@code deploy/claude-code/claude-agent} spells the same directory for a shell.
 */
final class ClaudeCodePaths {

  static final String DATA_DIR = "/data";
  static final String PROFILES_DIR = DATA_DIR + "/profiles";
  static final String WORKSPACE_DIR = DATA_DIR + "/workspace";
  static final String DEFAULT_PROFILE = "default";

  private static final Pattern NAME = Pattern.compile(ProfileSpec.NAME_PATTERN);

  private ClaudeCodePaths() {}

  static boolean isValidName(String name) {
    return name != null && NAME.matcher(name).matches();
  }

  /** The agent's {@code CLAUDE_CONFIG_DIR}; rejects anything that is not a name. */
  static String configDir(String profileName) {
    if (!isValidName(profileName)) throw new IllegalArgumentException("invalid profile name");
    return PROFILES_DIR + "/" + profileName;
  }

  static String settings(String configDir) { return configDir + "/settings.json"; }

  /** Claude Code's own state, MCP servers included. It rewrites this file as it runs, so
   *  nothing here ever writes it: the {@code claude} CLI does. */
  static String state(String configDir) { return configDir + "/.claude.json"; }

  static String instructions(String configDir) { return configDir + "/CLAUDE.md"; }

  static String memoryDir(String configDir) { return configDir + "/memory"; }

  static String memory(String configDir) { return memoryDir(configDir) + "/MEMORY.md"; }

  /** Claude Code's own login. Never read here, only watched for a change. */
  static String credentials(String configDir) { return configDir + "/.credentials.json"; }

  static String apiKey(String configDir) { return configDir + "/.api-key"; }

  /** Read by {@code claude-agent}, which starts the agent there. */
  static String workingDir(String configDir) { return configDir + "/.working-dir"; }

  static String skills(String configDir) { return configDir + "/skills"; }

  static String transcripts(String configDir) { return configDir + "/projects"; }
}
