package missioncontrol.fleet;

import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.Presentation;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The agent frameworks this build can deploy, for the UI to offer and to decide what an agent
 * page shows. Static for the life of the process: it is the classpath plus configuration.
 */
@RestController
@RequestMapping("/api/frameworks")
public class FrameworksController {

  /**
   * @param image        the repository a deploy pulls from
   * @param capabilities the optional surfaces this framework's agents have
   * @param isDefault    what a deploy that names no framework gets
   * @param presentation how the UI names and asks for what every framework has
   */
  public record FrameworkDto(
      String id, String label, String image, Set<AgentFramework.Capability> capabilities,
      boolean isDefault, Presentation presentation) {
  }

  private final Frameworks frameworks;

  public FrameworksController(Frameworks frameworks) {
    this.frameworks = frameworks;
  }

  @GetMapping
  public List<FrameworkDto> list() {
    AgentFramework fallback = frameworks.defaultFramework();
    return frameworks.all().stream()
        .map(f -> new FrameworkDto(
            f.id(), f.label(), frameworks.repository(f), frameworks.capabilities(f), f == fallback,
            f.presentation()))
        .toList();
  }
}
