package missioncontrol.docker;

import missioncontrol.framework.DockerHostRef;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Image;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.UpstreamUnavailableException;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * A framework's configured image: how its reference is resolved, which of its tags a host
 * already holds, and how a missing one is pulled.
 *
 * <p>Split out of {@link DockerGateway} because every other concern needs the same answer to
 * "what repository are we running?" — and a tag accidentally left on that answer has broken
 * the fleet's update badges and produced {@code repo:tag:tag} references before.
 */
@Component
public class ImageStore {

  private final DockerClients clients;
  private final Frameworks frameworks;

  public ImageStore(DockerClients clients, Frameworks frameworks) {
    this.clients = clients;
    this.frameworks = frameworks;
  }

  /** The framework's configured repository — see {@link Frameworks#repository}. */
  String repository(AgentFramework framework) {
    return frameworks.repository(framework);
  }

  /** A {@code repository:tag} reference for the requested tag, defaulting to {@code latest}. */
  String reference(AgentFramework framework, String version) {
    return repository(framework) + ":" + tagOf(version);
  }

  static String tagOf(String version) {
    return version == null || version.isBlank() ? "latest" : version;
  }

  /** Tags of the framework's image already present in this host's image store. */
  public Set<String> localImageTags(DockerHostRef host, AgentFramework framework) {
    String targetRepo = ImageRef.normalizeRepository(repository(framework));
    if (targetRepo.isBlank()) return Set.of();
    DockerClient client = clients.forUrl(host.url());
    Set<String> tags = new HashSet<>();
    // no withShowAll: that only adds intermediate and dangling layers, which carry a null or
    // <none> repo tag and are discarded immediately below
    // the daemon filters: listing every image takes longer than the browser waits on a host
    // that holds hundreds of them
    List<Image> images = client.listImagesCmd().withReferenceFilter(targetRepo).exec();
    for (Image image : images) {
      String[] repoTags = image.getRepoTags();
      if (repoTags == null) continue;
      for (String repoTag : repoTags) {
        if (repoTag == null || repoTag.contains("<none>")) continue;
        String[] parts = ImageRef.splitImage(repoTag);
        if (!targetRepo.equals(ImageRef.normalizeRepository(parts[0]))) continue;
        String tag = parts[1];
        if (tag != null && !tag.isBlank()) tags.add(tag);
      }
    }
    return tags;
  }

  /** The local image id for a reference, or null when the host does not hold it. */
  static String imageIdOf(DockerClient client, String image) {
    try {
      return client.inspectImageCmd(image).exec().getId();
    } catch (NotFoundException absent) {
      return null;
    }
  }

  /** Pulls a tag over the streaming client, whose socket carries no read timeout. */
  void pull(DockerHostRef host, String repository, String tag) {
    pull(clients.streamingForUrl(host.url()), repository, tag);
  }

  static void pull(DockerClient client, String repository, String tag) {
    // the name of an image built on the host: no registry serves it, and asking anyway makes the
    // daemon dial its own port 80 for a minute before it says so
    if (repository.startsWith("localhost/")) {
      throw new NoSuchElementException(repository + ":" + tag
          + " cannot be pulled — build it on that Docker host, or name a tag the host already has");
    }
    try (var callback = client.pullImageCmd(repository).withTag(tag)
        .exec(new PullImageResultCallback())) {
      if (!callback.awaitCompletion(180, TimeUnit.SECONDS)) {
        throw new UpstreamUnavailableException("image pull timed out: " + repository + ":" + tag);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new UpstreamUnavailableException("image pull interrupted", e);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new UpstreamUnavailableException("image pull failed: " + e.getMessage(), e);
    }
  }
}
