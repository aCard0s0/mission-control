package missioncontrol.agents.api;

import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * What an agent's headless runs do unless told otherwise, kept in the agent's own settings.
 *
 * @param allow tools and commands it may use without anybody to ask
 * @param deny  what it may never use; outranks every allow
 */
public record RunSettingsDto(
    String effort,
    String permissionMode,
    @Size(max = 500) List<String> allow,
    @Size(max = 500) List<String> deny) {
}
