package missioncontrol.framework;

import missioncontrol.agents.api.EnableWebhookPlatformRequest;
import missioncontrol.agents.api.OutboundWebhookRequest;
import missioncontrol.agents.api.SubscribeWebhookRequest;
import missioncontrol.agents.api.WebhooksDto;

/**
 * A profile's inbound and outbound webhooks.
 *
 * <p>The server speaks only this; each agent framework library implements it.
 */
public interface AgentWebhooks {

  WebhooksDto list(DockerHostRef host, String containerId, String profileName);

  WebhooksDto addOutbound(DockerHostRef host, String containerId, String profileName, OutboundWebhookRequest request);

  WebhooksDto updateOutbound(DockerHostRef host, String containerId, String profileName, int index, OutboundWebhookRequest request);

  WebhooksDto removeOutbound(DockerHostRef host, String containerId, String profileName, int index);

  WebhooksDto setPlatformEnabled(DockerHostRef host, String containerId, String profileName, EnableWebhookPlatformRequest request);

  WebhooksDto subscribe(DockerHostRef host, String containerId, String profileName, SubscribeWebhookRequest request);

  WebhooksDto remove(DockerHostRef host, String containerId, String profileName, String route);

  String test(DockerHostRef host, String containerId, String profileName, String route);

  String secret(DockerHostRef host, String containerId, String profileName, String route);
}
