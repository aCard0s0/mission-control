package missioncontrol.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Runtime configuration, bound from MC_* environment variables via
 * application.yml placeholders.
 *
 * @param apiBaseUrl      backend base url for the frontend; empty = same origin
 * @param dockerSocket    default local daemon endpoint
 * @param images          image repository per agent framework id; a framework without an
 *                        entry deploys from its library's default
 * @param defaultFramework the framework of a deploy that names none, and of a container that
 *                        carries no {@code mc.framework} label and matches no configured image
 * @param containerFilter substring that marks an unlabelled container as an agent
 * @param version         server version reported by /health
 * @param startupReconcile whether MCP catalog seeding and reconciliation run at
 *                         startup; false keeps a context test off any daemon
 */
@ConfigurationProperties(prefix = "mc")
public record AppProperties(
    String apiBaseUrl,
    String dockerSocket,
    java.util.Map<String, String> images,
    String defaultFramework,
    String containerFilter,
    String version,
    boolean startupReconcile) {
}
