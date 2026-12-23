package missioncontrol.framework;

import missioncontrol.agents.api.AgentSetupDto;
import missioncontrol.agents.api.EnvEntry;
import java.util.List;

/**
 * A profile's credentials and environment.
 *
 * <p>The server speaks only this; each agent framework library implements it.
 */
public interface AgentSetup {

  AgentSetupDto setup(DockerHostRef host, String containerId, String name);

  AgentSetupDto putEnv(DockerHostRef host, String containerId, String name, List<EnvEntry> entries);

  AgentSetupDto initEnv(DockerHostRef host, String containerId, String name);
}
