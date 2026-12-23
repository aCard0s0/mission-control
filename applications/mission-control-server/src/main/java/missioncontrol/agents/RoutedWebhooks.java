package missioncontrol.agents;

import missioncontrol.agents.api.EnableWebhookPlatformRequest;
import missioncontrol.agents.api.OutboundWebhookRequest;
import missioncontrol.agents.api.SubscribeWebhookRequest;
import missioncontrol.agents.api.WebhooksDto;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentWebhooks;
import missioncontrol.framework.DockerHostRef;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** AgentWebhooks for whichever framework runs in the container a call names — see {@link RoutedProfiles}. */
@Primary
@Component
public class RoutedWebhooks implements AgentWebhooks {

  private final Frameworks frameworks;

  RoutedWebhooks(Frameworks frameworks) {
    this.frameworks = frameworks;
  }

  private AgentWebhooks target(DockerHostRef host, String containerId) {
    AgentFramework framework = frameworks.of(host, containerId);
    AgentWebhooks target = framework.webhooks();
    if (target == null) {
      throw new UnsupportedOperationException(framework.label() + " agents have no webhooks");
    }
    return target;
  }

  @Override
  public WebhooksDto list(DockerHostRef host, String containerId, String profileName) {
    return target(host, containerId).list(host, containerId, profileName);
  }

  @Override
  public WebhooksDto addOutbound(DockerHostRef host, String containerId, String profileName, OutboundWebhookRequest request) {
    return target(host, containerId).addOutbound(host, containerId, profileName, request);
  }

  @Override
  public WebhooksDto updateOutbound(DockerHostRef host, String containerId, String profileName, int index, OutboundWebhookRequest request) {
    return target(host, containerId).updateOutbound(host, containerId, profileName, index, request);
  }

  @Override
  public WebhooksDto removeOutbound(DockerHostRef host, String containerId, String profileName, int index) {
    return target(host, containerId).removeOutbound(host, containerId, profileName, index);
  }

  @Override
  public WebhooksDto setPlatformEnabled(DockerHostRef host, String containerId, String profileName, EnableWebhookPlatformRequest request) {
    return target(host, containerId).setPlatformEnabled(host, containerId, profileName, request);
  }

  @Override
  public WebhooksDto subscribe(DockerHostRef host, String containerId, String profileName, SubscribeWebhookRequest request) {
    return target(host, containerId).subscribe(host, containerId, profileName, request);
  }

  @Override
  public WebhooksDto remove(DockerHostRef host, String containerId, String profileName, String route) {
    return target(host, containerId).remove(host, containerId, profileName, route);
  }

  @Override
  public String test(DockerHostRef host, String containerId, String profileName, String route) {
    return target(host, containerId).test(host, containerId, profileName, route);
  }

  @Override
  public String secret(DockerHostRef host, String containerId, String profileName, String route) {
    return target(host, containerId).secret(host, containerId, profileName, route);
  }
}
