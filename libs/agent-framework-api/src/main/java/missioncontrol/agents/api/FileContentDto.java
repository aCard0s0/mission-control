package missioncontrol.agents.api;

/**
 * Part of a file. The next part starts at {@code offset + length}.
 *
 * @param encoding  {@code utf8} when these bytes are text, else {@code base64}
 * @param size      of the whole file, as {@code sha256} is of the whole file
 * @param length    how many bytes {@code content} stands for
 * @param truncated whether the file goes on after them
 */
public record FileContentDto(
    String path, String content, String encoding, long offset, long length, long size,
    String sha256, String mode, boolean truncated) {
}
