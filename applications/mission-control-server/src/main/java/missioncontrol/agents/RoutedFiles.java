package missioncontrol.agents;

import missioncontrol.agents.api.FileContentDto;
import missioncontrol.agents.api.FileListingDto;
import missioncontrol.agents.api.FileWrittenDto;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFiles;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.DockerHostRef;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** AgentFiles for whichever framework runs in the container a call names — see {@link RoutedProfiles}. */
@Primary
@Component
public class RoutedFiles implements AgentFiles {

  private final Frameworks frameworks;

  RoutedFiles(Frameworks frameworks) {
    this.frameworks = frameworks;
  }

  private AgentFiles target(DockerHostRef host, String containerId) {
    AgentFramework framework = frameworks.require(host, containerId);
    AgentFiles target = framework.files();
    if (target == null) {
      throw new UnsupportedOperationException(
          "files of a " + framework.label() + " container are not served here");
    }
    return target;
  }

  @Override
  public FileListingDto list(DockerHostRef host, String containerId, String path) {
    return target(host, containerId).list(host, containerId, path);
  }

  @Override
  public FileContentDto read(DockerHostRef host, String containerId, String path, long offset, int limit) {
    return target(host, containerId).read(host, containerId, path, offset, limit);
  }

  @Override
  public FileWrittenDto write(DockerHostRef host, String containerId, String path, byte[] content, String mode, String ifSha256) {
    return target(host, containerId).write(host, containerId, path, content, mode, ifSha256);
  }

  @Override
  public FileWrittenDto move(DockerHostRef host, String containerId, String from, String to, boolean overwrite) {
    return target(host, containerId).move(host, containerId, from, to, overwrite);
  }

  @Override
  public void delete(DockerHostRef host, String containerId, String path, boolean recursive) {
    target(host, containerId).delete(host, containerId, path, recursive);
  }
}
