package missioncontrol.agents.api;

import jakarta.validation.constraints.NotBlank;

public record MoveFileRequest(@NotBlank String from, @NotBlank String to, boolean overwrite) {
}
