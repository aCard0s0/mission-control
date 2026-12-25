package missioncontrol.framework.openclaw;

import missioncontrol.framework.ProfileSpec;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Container-side paths of an OpenClaw agent, and the one rule that stops a URL-sourced name
 * from reaching a path or an argv unchecked.
 *
 * <p>Mission Control's {@code default} profile is OpenClaw's {@code main} agent — the one the
 * image creates. Every other profile is an agent of the same id.
 */
final class OpenClawPaths {

  static final String STATE_DIR = "/home/node/.openclaw";
  static final String CONFIG_FILE = STATE_DIR + "/openclaw.json";
  static final String ENV_FILE = STATE_DIR + "/.env";
  static final String LOG_DIR = STATE_DIR + "/logs";
  static final String SHARED_SKILLS_DIR = STATE_DIR + "/skills";
  static final String DEFAULT_PROFILE = "default";
  static final String MAIN_AGENT = "main";

  /** {@code main} is the default profile's own id; the other two OpenClaw reserves. */
  private static final Set<String> RESERVED = Set.of(MAIN_AGENT, "openclaw", "crestodian");

  private static final Pattern NAME = Pattern.compile(ProfileSpec.NAME_PATTERN);

  private OpenClawPaths() {}

  static boolean isValidName(String name) {
    return name != null && NAME.matcher(name).matches();
  }

  /** The OpenClaw agent id for a profile name; rejects anything that is not one. */
  static String agentId(String profileName) {
    if (DEFAULT_PROFILE.equals(profileName)) return MAIN_AGENT;
    if (!isValidName(profileName) || RESERVED.contains(profileName)) {
      throw new IllegalArgumentException("invalid profile name");
    }
    return profileName;
  }

  static String profileName(String agentId) {
    return MAIN_AGENT.equals(agentId) ? DEFAULT_PROFILE : agentId;
  }

  /** Where an agent's workspace is created when Mission Control creates the agent. */
  static String defaultWorkspace(String profileName) {
    String id = agentId(profileName);
    return MAIN_AGENT.equals(id) ? STATE_DIR + "/workspace" : STATE_DIR + "/workspace-" + id;
  }

  static String skillsDir(String workspace) {
    return workspace + "/skills";
  }
}
