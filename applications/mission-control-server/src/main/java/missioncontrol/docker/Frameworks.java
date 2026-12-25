package missioncontrol.docker;

import missioncontrol.config.AppProperties;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentFramework.Capability;
import missioncontrol.framework.DockerHostRef;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The agent frameworks on the classpath, and the one answer to "which of them runs in this
 * container".
 *
 * <p>This is the whole of what the server knows about frameworks: a library contributes an
 * {@link AgentFramework} bean and everything else asks here. Nothing in the server names one.
 *
 * <p>A container's framework is the {@code mc.framework} label written at deploy time. A
 * container without it — one deployed before the label existed, or one the operator started by
 * hand — is matched on its image repository, and failing that is the configured default.
 */
@Component
public class Frameworks {

  private final Map<String, AgentFramework> byId = new LinkedHashMap<>();
  private final AppProperties props;
  private final DockerClients clients;

  public Frameworks(List<AgentFramework> frameworks, AppProperties props, DockerClients clients) {
    for (AgentFramework framework : frameworks) {
      if (byId.put(framework.id(), framework) != null) {
        throw new IllegalStateException("two agent frameworks share the id " + framework.id());
      }
    }
    this.props = props;
    this.clients = clients;
    if (!byId.containsKey(props.defaultFramework())) {
      throw new IllegalStateException(
          "mc.default-framework names no installed agent framework: " + props.defaultFramework());
    }
  }

  public List<AgentFramework> all() {
    return List.copyOf(byId.values());
  }

  public AgentFramework defaultFramework() {
    return byId.get(props.defaultFramework());
  }

  /** What a framework's agents can do here: one that can run them but keeps no jobs has them kept
   *  by this server — see {@code schedules}. */
  public Set<Capability> capabilities(AgentFramework framework) {
    Set<Capability> capabilities = EnumSet.noneOf(Capability.class);
    capabilities.addAll(framework.capabilities());
    if (framework.runs() != null) capabilities.add(Capability.CRON);
    return capabilities;
  }

  /** The framework a request named; blank means the default. An unknown id is the caller's error. */
  public AgentFramework byId(String id) {
    if (id == null || id.isBlank()) return defaultFramework();
    AgentFramework framework = byId.get(id);
    if (framework == null) throw new IllegalArgumentException("unknown agent framework: " + id);
    return framework;
  }

  /**
   * The framework running in a container.
   *
   * <p>ponytail: one inspect per call, uncached. Labels and image never change for a container
   * id, so an id-keyed map is safe if this ever shows up in a profile — nothing has asked yet.
   */
  public AgentFramework of(DockerHostRef host, String containerId) {
    var config = clients.forUrl(host.url()).inspectContainerCmd(containerId).exec().getConfig();
    if (config == null) return defaultFramework();
    return of(config.getLabels(), config.getImage());
  }

  /**
   * As {@link #of}, for a container that is known to be an agent's. Falling back to the default is
   * right for a page about a container somebody opened; a command or a file change must not reach
   * a database that happens to run on the same host.
   */
  public AgentFramework require(DockerHostRef host, String containerId) {
    var config = clients.forUrl(host.url()).inspectContainerCmd(containerId).exec().getConfig();
    AgentFramework framework = config == null ? null : known(config.getLabels(), config.getImage());
    if (framework == null) throw new NoSuchElementException("not an agent container: " + containerId);
    return framework;
  }

  /** The whole id of a container that was named, or given by the start of its id. */
  public String fullId(DockerHostRef host, String containerId) {
    return clients.forUrl(host.url()).inspectContainerCmd(containerId).exec().getId();
  }

  /** Refuses a name or a shortened id: what is kept about a container is found, and moved to the
   *  one that replaces it, by the whole id. */
  public void requireFullId(DockerHostRef host, String containerId) {
    if (!fullId(host, containerId).equals(containerId)) {
      throw new IllegalArgumentException(
          "containerId must be the whole id, as GET /api/containers lists it");
    }
  }

  AgentFramework of(Map<String, String> labels, String image) {
    AgentFramework known = known(labels, image);
    return known != null ? known : defaultFramework();
  }

  private AgentFramework known(Map<String, String> labels, String image) {
    AgentFramework labelled = labels == null ? null : byId.get(labels.get(ManagedContainer.FRAMEWORK_LABEL));
    return labelled != null ? labelled : byImage(image);
  }

  /** The framework whose configured repository this image reference belongs to, or null. */
  AgentFramework byImage(String image) {
    if (image == null || image.isBlank()) return null;
    String repository = ImageRef.normalizeRepository(ImageRef.splitImage(image)[0]);
    for (AgentFramework framework : byId.values()) {
      String configured = repository(framework);
      if (configured.isBlank()) continue;
      if (repository.equals(ImageRef.normalizeRepository(configured))) return framework;
    }
    return null;
  }

  /**
   * The image repository a framework is deployed from: the operator's {@code mc.images.<id>},
   * else — when there is no such entry at all — the library's own default. Tag-stripped — the property is documented as a repository,
   * but a tag left on it has produced {@code repo:tag:tag} references before.
   */
  public String repository(AgentFramework framework) {
    String configured = props.images() == null ? null : props.images().get(framework.id());
    if (configured == null) return ImageRef.splitImage(framework.runtime().defaultImage())[0];
    // present but blank is the operator saying "none": the fleet then falls back to the name
    // filter, and no tag is ever listed or pulled for this framework
    return configured.isBlank() ? "" : ImageRef.splitImage(configured)[0];
  }
}
