package missioncontrol.docker;

import missioncontrol.config.AppProperties;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.hermes.AgentsWiring;
import java.util.List;

/**
 * The one agent framework the server's tests deploy — Hermes, from its library's fixture — and
 * the registry holding it. Server tests name a framework only through here.
 */
public final class TestFrameworks {

  /** Hermes over a mocked exec seam: a real {@code RuntimeSpec}, nothing that runs. */
  public static final AgentFramework HERMES = AgentsWiring.framework();

  private TestFrameworks() {}

  /** The registry as Spring builds it, holding {@link #HERMES} alone. */
  public static Frameworks of(DockerClients clients, AppProperties props) {
    return new Frameworks(List.of(HERMES), props, clients);
  }
}
