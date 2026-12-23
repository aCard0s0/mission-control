package missioncontrol.framework.claudecode;

import missioncontrol.framework.ContainerExec;
import missioncontrol.framework.ContainerFiles;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** Every read and write this library makes inside a Claude Code container. */
@Component
class ClaudeCodeContainer extends ContainerFiles {

  static final String USER = "node";

  private static final Duration TIMEOUT = Duration.ofSeconds(60);

  ClaudeCodeContainer(ContainerExec exec) {
    super(exec, USER, "Claude Code command", TIMEOUT);
  }

  /** {@code claude <args>} as one agent. */
  static List<String> claude(String profileName, String... args) {
    List<String> command = new ArrayList<>(List.of(
        "env", "CLAUDE_CONFIG_DIR=" + ClaudeCodePaths.configDir(profileName), "claude"));
    command.addAll(List.of(args));
    return command;
  }
}
