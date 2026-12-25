package missioncontrol.schedules;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * @param schedule  {@code every 30m} or five-field cron
 * @param repeat    how many cycles to start; null for no limit
 * @param until     an ISO-8601 time after which none starts; null for no limit
 * @param steps     one agent after the other; the first that fails ends the cycle
 * @param finalStep run once, when the schedule is over
 */
public record CreateScheduleRequest(
    @NotBlank String hostId,
    @NotBlank String containerId,
    @NotBlank @Size(max = 100) String name,
    @NotBlank String schedule,
    @Min(1) @Max(100_000) Integer repeat,
    String until,
    @NotEmpty @Size(max = 50) List<@NotNull @Valid ScheduleStep> steps,
    @Valid ScheduleStep finalStep) {
}
