package missioncontrol.framework.claudecode;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import missioncontrol.agents.api.FileContentDto;
import missioncontrol.agents.api.FileListingDto;
import missioncontrol.agents.api.FileWrittenDto;
import missioncontrol.framework.AgentFiles;
import missioncontrol.framework.DockerHostRef;
import org.springframework.stereotype.Component;

/** {@code /data/workspace}, where the container's agents work together. {@code files.js} does it. */
@Component
class ClaudeCodeFiles implements AgentFiles {

  private static final String SCRIPT = ClaudeCodeContainer.script("files.js");

  private final ClaudeCodeContainer container;

  ClaudeCodeFiles(ClaudeCodeContainer container) {
    this.container = container;
  }

  @Override
  public FileListingDto list(DockerHostRef host, String containerId, String path) {
    return call(host, containerId, "list", args().put("path", path), null, FileListingDto.class);
  }

  @Override
  public FileContentDto read(
      DockerHostRef host, String containerId, String path, long offset, int limit) {
    return call(host, containerId, "read",
        args().put("path", path).put("offset", offset).put("limit", limit), null, FileContentDto.class);
  }

  @Override
  public FileWrittenDto write(DockerHostRef host, String containerId, String path, byte[] content,
      String mode, String ifSha256) {
    return call(host, containerId, "write", args().put("path", path).put("mode", mode)
        .put("ifSha256", ifSha256).put("length", content.length), content, FileWrittenDto.class);
  }

  @Override
  public FileWrittenDto move(
      DockerHostRef host, String containerId, String from, String to, boolean overwrite) {
    return call(host, containerId, "move",
        args().put("path", from).put("to", to).put("overwrite", overwrite), null, FileWrittenDto.class);
  }

  @Override
  public void delete(DockerHostRef host, String containerId, String path, boolean recursive) {
    call(host, containerId, "delete", args().put("path", path).put("recursive", recursive), null,
        JsonNode.class);
  }

  private static ObjectNode args() {
    return ClaudeCodeSettings.JSON.createObjectNode();
  }

  private <T> T call(DockerHostRef host, String containerId, String operation, ObjectNode args,
      byte[] stdin, Class<T> type) {
    return container.call(
        host, containerId, SCRIPT, operation, ClaudeCodePaths.WORKSPACE_DIR, args, stdin, type);
  }
}
