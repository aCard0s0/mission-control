package missioncontrol.framework.hermes;

import missioncontrol.framework.AgentCron;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.AgentSetup;
import missioncontrol.framework.AgentWebhooks;
import missioncontrol.framework.Presentation;
import missioncontrol.framework.RuntimeSpec;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Hermes Agent, as the server sees it: the image contract and the four surfaces.
 *
 * <p>Everything the server used to know about Hermes by name lives here — the data mount, the
 * exec user, the seed commands, the readiness script and the release probe.
 */
@Component
public class HermesFramework implements AgentFramework {

  public static final String ID = "hermes";

  private static final RuntimeSpec RUNTIME = new RuntimeSpec(
      "nousresearch/hermes-agent",
      ProfilePaths.HERMES_HOME,
      "hermes",
      List.of("gateway", "run"),
      // the image's read-only install tree
      List.of("/opt/hermes"),
      "HERMES_WRITE_SAFE_ROOT",
      // The release as Hermes itself knows it: hermes_cli/__init__.py carries __release_date__.
      List.of("sh", "-c",
          "sed -n 's/^__release_date__ = \"\\(.*\\)\"/\\1/p' /opt/hermes/hermes_cli/__init__.py 2>/dev/null || true"));

  private static final String READINESS = """
      set -eu
      for profile in "$@"; do
        if [ "$profile" = default ]; then
          dir=/opt/data
          test -r "$dir/config.yaml" || { echo "profile config is unreadable: $profile" >&2; exit 1; }
        else
          dir="/opt/data/profiles/$profile"
          test -d "$dir" || { echo "profile directory is missing: $profile" >&2; exit 1; }
          if [ -e "$dir/config.yaml" ]; then
            test -r "$dir/config.yaml" || { echo "profile config is unreadable: $profile" >&2; exit 1; }
          fi
        fi
        if [ -e "$dir/.env" ]; then
          test -r "$dir/.env" || { echo "profile environment is unreadable: $profile" >&2; exit 1; }
        fi
      done
      hermes profile list >/dev/null 2>&1 || { echo "hermes profile list failed" >&2; exit 1; }
      tries=0
      while true; do
        if detail="$(hermes gateway status 2>&1)" && printf '%s' "$detail" | grep -q 'Gateway is running'; then
          break
        fi
        tries=$((tries + 1))
        if [ "$tries" -ge 30 ]; then
          echo "default gateway not ready: $(printf '%s' "$detail" | tail -n 1)" >&2
          exit 1
        fi
        sleep 1
      done
      """;

  private final HermesProfiles profiles;
  private final HermesSetup setup;
  private final HermesCron cron;
  private final HermesWebhooks webhooks;

  HermesFramework(
      HermesProfiles profiles, HermesSetup setup, HermesCron cron, HermesWebhooks webhooks) {
    this.profiles = profiles;
    this.setup = setup;
    this.cron = cron;
    this.webhooks = webhooks;
  }

  @Override public String id() { return ID; }

  @Override public String label() { return "Hermes"; }

  @Override public RuntimeSpec runtime() { return RUNTIME; }

  /**
   * {@code true} first: a one-shot runs the image's init hooks before its command, which is
   * what seeds the default profile. Then one {@code profile create} per seed profile.
   */
  @Override
  public List<List<String>> bootstrapCommands(List<String> seedProfiles) {
    List<List<String>> commands = new ArrayList<>();
    commands.add(List.of("true"));
    for (String profile : seedProfiles) {
      commands.add(List.of("profile", "create", profile, "--no-alias"));
    }
    return commands;
  }

  @Override
  public List<String> readinessCommand(List<String> seedProfiles) {
    List<String> command = new ArrayList<>(List.of("sh", "-c", READINESS, "_", "default"));
    command.addAll(seedProfiles);
    return command;
  }

  @Override public AgentProfiles profiles() { return profiles; }

  @Override public AgentSetup setup() { return setup; }

  @Override public AgentCron cron() { return cron; }

  @Override public AgentWebhooks webhooks() { return webhooks; }

  @Override
  public Set<Capability> capabilities() {
    // named one by one: "all of them" would claim whatever the next framework brings
    return EnumSet.of(Capability.SETUP, Capability.CRON, Capability.WEBHOOKS, Capability.SKILLS,
        Capability.MCP, Capability.SESSIONS, Capability.SESSION_DELETE, Capability.PAUSE,
        Capability.LOGS, Capability.CLONE, Capability.AUXILIARY_MODEL);
  }

  /** {@code -p} is for named profiles only: {@code default} lives at the home itself. */
  @Override
  public Presentation presentation() {
    return new Presentation("hermes", "hermes -p " + Presentation.NAME,
        "SOUL.md", "MEMORY.md", "config.yaml", true, List.of(), false,
        null, "/opt/data/logs/gateways/" + Presentation.NAME);
  }
}
