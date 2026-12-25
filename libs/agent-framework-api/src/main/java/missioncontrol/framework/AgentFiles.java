package missioncontrol.framework;

import missioncontrol.agents.api.FileContentDto;
import missioncontrol.agents.api.FileListingDto;
import missioncontrol.agents.api.FileWrittenDto;

/**
 * The folder the agents of one container share, for reading and changing its files from outside.
 *
 * <p>A path is absolute, or relative to that folder. An implementation resolves it inside the
 * container, symbolic links included, and answers an {@link IllegalArgumentException} for one
 * that leaves the folder or names a credential file; {@link java.util.NoSuchElementException}
 * for one that is not there; {@link ResourceConflictException} for a change somebody else's
 * change got in the way of.
 */
public interface AgentFiles {

  int MAX_WRITE_BYTES = 2 * 1024 * 1024;
  int MAX_READ_BYTES = 1024 * 1024;

  FileListingDto list(DockerHostRef host, String containerId, String path);

  /** Part of a file, counted in bytes. */
  FileContentDto read(DockerHostRef host, String containerId, String path, long offset, int limit);

  /**
   * Creates or replaces a file whole, with its missing parent folders.
   *
   * @param mode     octal permissions; null keeps what the file has, or 0644 for a new one
   * @param ifSha256 write only while the file has this content; null writes regardless
   */
  FileWrittenDto write(DockerHostRef host, String containerId, String path, byte[] content,
      String mode, String ifSha256);

  FileWrittenDto move(DockerHostRef host, String containerId, String from, String to, boolean overwrite);

  void delete(DockerHostRef host, String containerId, String path, boolean recursive);
}
