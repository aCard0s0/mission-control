package missioncontrol.fleet;

import missioncontrol.docker.Frameworks;

import missioncontrol.framework.DockerHostRef;
import missioncontrol.docker.ImageCatalogService;
import missioncontrol.docker.ImageTagsDto;
import missioncontrol.hosts.HostService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/images")
public class ImagesController {

  private final ImageCatalogService catalog;
  private final HostService hosts;
  private final Frameworks frameworks;

  public ImagesController(ImageCatalogService catalog, HostService hosts, Frameworks frameworks) {
    this.frameworks = frameworks;
    this.catalog = catalog;
    this.hosts = hosts;
  }

  @GetMapping("/tags")
  public ImageTagsDto tags(
      @RequestParam String hostId,
      @RequestParam(defaultValue = "true") boolean remote,
      @RequestParam(required = false) String framework) {
    // requireConnected rather than a local status check: a daemon that is down is an
    // upstream failure (503), not a bad request — which is now how every endpoint that
    // needs a live host resolves it
    DockerHostRef host = hosts.requireConnected(hostId);
    return catalog.tags(host, frameworks.byId(framework), remote);
  }
}
