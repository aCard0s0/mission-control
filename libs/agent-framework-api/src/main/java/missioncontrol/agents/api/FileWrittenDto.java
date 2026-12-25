package missioncontrol.agents.api;

/** A file as a write or a move left it; {@code sha256} is null for a folder. */
public record FileWrittenDto(String path, long size, String sha256, String mode) {
}
