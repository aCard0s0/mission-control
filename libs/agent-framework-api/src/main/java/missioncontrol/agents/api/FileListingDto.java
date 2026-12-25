package missioncontrol.agents.api;

import java.util.List;

/** @param truncated whether the folder holds more than is listed */
public record FileListingDto(String path, List<Entry> entries, boolean truncated) {

  /**
   * @param type       {@code file}, {@code dir}, {@code link} or {@code other}
   * @param mode       octal permissions, for example {@code 0644}
   * @param modifiedAt epoch milliseconds
   */
  public record Entry(String name, String type, long size, String mode, long modifiedAt) {}
}
