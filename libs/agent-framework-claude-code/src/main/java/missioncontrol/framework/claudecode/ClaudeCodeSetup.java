package missioncontrol.framework.claudecode;

import missioncontrol.agents.api.AgentSetupDto;
import missioncontrol.agents.api.ApiKeyStatusDto;
import missioncontrol.agents.api.EnvEntry;
import missioncontrol.framework.AgentSetup;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.ModelProviderRegistry;
import missioncontrol.framework.Secrets;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * The keys a blueprint carries, onto an agent. The Setup page itself is not offered: signing in
 * is {@code /login} in the terminal, and there is no messaging platform to report on.
 */
@Service
class ClaudeCodeSetup implements AgentSetup {

  private static final String API_KEY = ModelProviderRegistry.envVar(ClaudeCodeProfiles.PROVIDER);

  private final ClaudeCodeContainer container;
  private final ClaudeCodeSettings settings;

  ClaudeCodeSetup(ClaudeCodeContainer container, ClaudeCodeSettings settings) {
    this.container = container;
    this.settings = settings;
  }

  @Override
  public AgentSetupDto setup(DockerHostRef host, String containerId, String name) {
    String dir = ClaudeCodePaths.configDir(name);
    String file = ClaudeCodePaths.apiKey(dir);
    String config = ClaudeCodePaths.settings(dir);
    Map<String, String> files = container.readFiles(host, containerId, List.of(file, config));
    String key = files.get(file);
    return new AgentSetupDto(config, !files.get(config).isBlank(),
        List.of(new ApiKeyStatusDto("Anthropic", API_KEY, !key.isBlank(), Secrets.mask(key), null)),
        List.of(), List.of(), List.of());
  }

  /** The Anthropic key to its own file; any other variable to the settings' {@code env}. */
  @Override
  public AgentSetupDto putEnv(
      DockerHostRef host, String containerId, String name, List<EnvEntry> entries) {
    for (EnvEntry entry : entries) {
      if (entry.value() == null || entry.value().isBlank()) continue;
      if (API_KEY.equals(entry.key())) {
        settings.writeApiKey(host, containerId, name, entry.value());
      } else {
        settings.edit(host, containerId, name,
            json -> json.withObject("/env").put(entry.key(), entry.value()));
      }
    }
    return setup(host, containerId, name);
  }

  @Override
  public AgentSetupDto initEnv(DockerHostRef host, String containerId, String name) {
    throw new UnsupportedOperationException("a Claude Code agent has no .env file to create");
  }
}
