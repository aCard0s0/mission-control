package missioncontrol.agents.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * One header (or, for a stdio server, one environment variable) whose value is taken from a saved
 * credential, on the server: whoever connects the server never has to hold the token.
 *
 * @param name   the header or variable to fill. Said separately from {@code key} because the two
 *               rarely match: {@code Authorization} is filled from {@code GITHUB_TOKEN}
 * @param key    the entry of the credential to read
 * @param prefix put before the value as it is, for example {@code "Bearer "}
 */
public record McpCredentialRef(
    @NotBlank String name,
    @NotBlank String credentialId,
    @NotBlank String key,
    @Size(max = 64) String prefix) {
}
