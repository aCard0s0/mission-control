package missioncontrol.agents.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import missioncontrol.framework.AgentRuns;

/**
 * One prompt for an agent to work on by itself. What is null is as the agent's settings have it.
 *
 * @param allowedTools    rules added to the agent's own for this run; a deny outranks them
 * @param timeoutSeconds  counted from when it starts, not while it waits for its turn
 */
public record RunRequest(
    @NotBlank @Size(max = 200_000) String prompt,
    String model,
    String effort,
    String permissionMode,
    @Size(max = 100) List<String> allowedTools,
    @Size(max = 100) List<String> disallowedTools,
    @Min(1) @Max(AgentRuns.MAX_TIMEOUT_SECONDS) Integer timeoutSeconds) {
}
