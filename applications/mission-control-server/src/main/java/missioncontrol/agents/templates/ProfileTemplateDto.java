package missioncontrol.agents.templates;

import missioncontrol.secrets.SecretRef;
import java.util.List;

/** A profile template as returned to the client (secrets masked). */
public record ProfileTemplateDto(
    String id,
    String name,
    String icon,
    String description,
    String category,
    String provider,
    String model,
    String baseUrl,
    String cwd,
    String soul,
    String memory,
    List<String> skills,
    List<String> librarySkillIds,
    List<String> guideIds,
    List<McpServerSpec> mcpServers,
    List<SecretRef> secrets,
    long createdAt,
    long updatedAt) {
}
