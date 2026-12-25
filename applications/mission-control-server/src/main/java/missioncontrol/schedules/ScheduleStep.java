package missioncontrol.schedules;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import missioncontrol.agents.api.RunRequest;
import missioncontrol.framework.AgentRuns;

/**
 * One agent's turn in a cycle: a {@link RunRequest}, whose it is, and when it is worth making.
 *
 * @param when null runs it every time
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScheduleStep(
    @NotBlank String agent,
    @NotBlank @Size(max = 200_000) String prompt,
    String model,
    String effort,
    String permissionMode,
    @Size(max = 100) List<String> allowedTools,
    @Size(max = 100) List<String> disallowedTools,
    @Min(1) @Max(AgentRuns.MAX_TIMEOUT_SECONDS) Integer timeoutSeconds,
    @Valid When when) {

  /** @param files a file name, {@code *} allowed, in a folder the agents share: the step runs
   *               while there is one */
  public record When(@NotBlank String files) {}

  RunRequest request() {
    return new RunRequest(prompt, model, effort, permissionMode, allowedTools, disallowedTools,
        timeoutSeconds);
  }

  ScheduleStep withPrompt(String other) {
    return new ScheduleStep(agent, other, model, effort, permissionMode, allowedTools,
        disallowedTools, timeoutSeconds, when);
  }
}
