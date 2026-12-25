package missioncontrol.agents.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** See {@link missioncontrol.framework.AgentFiles#write}. */
public record WriteFileRequest(
    @NotBlank String path,
    @NotNull String content,
    @Pattern(regexp = "utf8|base64", message = "must be utf8 or base64") String encoding,
    @Pattern(regexp = "0?[0-7]{3}", message = "must be octal permissions, for example 0644") String mode,
    @Pattern(regexp = "[0-9a-f]{64}", message = "must be the sha256 a read answered") String ifSha256) {
}
