package missioncontrol.docker;

import missioncontrol.framework.DockerHostRef;

import static missioncontrol.docker.ContainerIds.shortId;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.api.model.AccessMode;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.RuntimeSpec;
import missioncontrol.framework.ResourceConflictException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Moving a managed container onto another tag of its framework's image.
 *
 * <p>Split out of {@link DockerGateway} because an upgrade is the one operation that can
 * destroy an Agent: it recreates the container against the existing data volume, so it
 * refuses anything this dashboard did not deploy, parks the original rather than removing
 * it, and only drops it once the replacement has passed its readiness checks.
 */
@Component
public class ContainerUpgrader {

  private static final Logger log = LoggerFactory.getLogger(ContainerUpgrader.class);

  private final DockerClients clients;
  private final Frameworks frameworks;
  private final ImageStore images;
  private final DeploymentReadiness readiness;
  private final DockerNetworks networks;

  public ContainerUpgrader(
      DockerClients clients, Frameworks frameworks, ImageStore images,
      DeploymentReadiness readiness, DockerNetworks networks) {
    this.clients = clients;
    this.frameworks = frameworks;
    this.images = images;
    this.readiness = readiness;
    this.networks = networks;
  }

  /**
   * Inspects a container and refuses anything this dashboard did not deploy.
   * Upgrading recreates the container against an existing data volume, so a
   * mismatch here would attach someone else's container to an agent's data.
   */
  public ManagedContainerSpec inspectManaged(DockerHostRef host, String containerId) {
    return inspectManaged(clients.forUrl(host.url()), containerId);
  }

  private ManagedContainerSpec inspectManaged(DockerClient client, String containerId) {
    InspectContainerResponse inspected = client.inspectContainerCmd(containerId).exec();
    ContainerConfig config = inspected.getConfig();
    Map<String, String> labels = config == null || config.getLabels() == null
        ? Map.of() : config.getLabels();

    if (!ManagedContainer.isManaged(labels)) {
      throw new IllegalArgumentException("not a Mission Control-managed container");
    }
    String dataVolume = ManagedContainer.dataVolumeOf(labels);
    if (dataVolume == null) {
      throw new IllegalArgumentException("container has no recorded managed data volume");
    }
    String[] imageParts = ImageRef.splitImage(config.getImage());
    AgentFramework framework = frameworks.of(labels, config.getImage());
    if (!ImageRef.normalizeRepository(imageParts[0])
        .equals(ImageRef.normalizeRepository(frameworks.repository(framework)))) {
      throw new IllegalArgumentException(
          "container does not run the configured " + framework.label() + " image");
    }

    String name = inspected.getName() == null ? "" : inspected.getName();
    if (name.startsWith("/")) name = name.substring(1);

    HostConfig hostConfig = inspected.getHostConfig();
    String primaryNetwork = hostConfig == null || hostConfig.getNetworkMode() == null
        ? null : hostConfig.getNetworkMode();

    var state = inspected.getState();
    return new ManagedContainerSpec(
        inspected.getId(), name, imageParts[1], inspected.getImageId(), labels,
        hostConfig == null || hostConfig.getBinds() == null ? List.of() : List.of(hostConfig.getBinds()),
        hostConfig == null ? null : hostConfig.getPortBindings(),
        config.getExposedPorts() == null ? List.of() : List.of(config.getExposedPorts()),
        hostConfig != null && Boolean.TRUE.equals(hostConfig.getPublishAllPorts()),
        hostConfig == null ? null : hostConfig.getRestartPolicy(),
        config.getCmd() == null ? null : List.of(config.getCmd()),
        config.getEntrypoint() == null ? null : List.of(config.getEntrypoint()),
        config.getEnv() == null ? null : List.of(config.getEnv()),
        config.getUser(), config.getWorkingDir(),
        primaryNetwork, reattachableNetworks(inspected, primaryNetwork, containerId),
        state != null && Boolean.TRUE.equals(state.getRunning()),
        dataVolume,
        hostConfig == null ? null : hostConfig.getMemory(),
        hostConfig == null ? null : hostConfig.getNanoCPUs(),
        hostConfig == null ? null : hostConfig.getShmSize(),
        hostConfig == null || hostConfig.getExtraHosts() == null
            ? List.of() : List.of(hostConfig.getExtraHosts()));
  }

  /** The networks the replacement has to be connected to by hand: the primary and the
   *  built-ins come back with a new container, only user-defined ones (notably the managed
   *  MCP network) do not. */
  private static Map<String, List<String>> reattachableNetworks(
      InspectContainerResponse inspected, String primaryNetwork, String containerId) {
    Map<String, List<String>> extraNetworks = new LinkedHashMap<>();
    var settings = inspected.getNetworkSettings();
    if (settings == null || settings.getNetworks() == null) return extraNetworks;
    for (var entry : settings.getNetworks().entrySet()) {
      if (entry.getKey().equals(primaryNetwork)
          || DockerNetworks.BUILTIN_NETWORKS.contains(entry.getKey())) {
        continue;
      }
      List<String> aliases = entry.getValue() == null || entry.getValue().getAliases() == null
          ? List.of()
          : entry.getValue().getAliases().stream()
              .filter(alias -> !containerId.startsWith(alias))   // drop the auto short-id alias
              .toList();
      extraNetworks.put(entry.getKey(), aliases);
    }
    return extraNetworks;
  }

  /**
   * Moves a managed container onto another tag of the Hermes image, keeping its
   * name, labels, networks, published ports and — crucially — its data volume, so
   * profiles, souls, skills and credentials survive.
   *
   * <p>The old container is renamed aside rather than removed, and is only
   * dropped once the replacement passes its readiness checks. That keeps a real
   * rollback target: the original container object, its id, and its logs.
   */
  public UpgradeResult upgrade(DockerHostRef host, String containerId, String version) {
    return upgrade(host, containerId, version, HostAccess.NONE);
  }

  /**
   * As above, with host access laid over what the container already has. A port, variable or
   * mount is create-time, so the recreate an update already is happens to be the one moment
   * one can be added to an existing Agent — which is why the tag it already runs is allowed
   * here when access comes with it.
   */
  public UpgradeResult upgrade(
      DockerHostRef host, String containerId, String version, HostAccess access) {
    DockerClient client = clients.forUrl(host.url());
    ManagedContainerSpec spec = inspectManaged(client, containerId);

    // the label, or for a container deployed before it existed, the default — inspectManaged
    // has already refused a container whose image is not that framework's
    AgentFramework framework = frameworks.of(spec.labels(), null);
    access.checkAgainst(framework.runtime());
    String tag = ImageStore.tagOf(version);
    String repository = images.repository(framework);
    String image = repository + ":" + tag;

    // Pull before touching the running container: a bad tag or an unreachable
    // registry then costs nothing, instead of leaving the Agent stopped.
    //
    // A floating tag is pulled even when it is already in the local store, because that is
    // the whole point of moving onto one: the local `latest` is precisely what is stale. The
    // conflict check below compares image ids, so without this refresh a container asking to
    // move onto a newer `latest` is told it already runs it.
    String targetImageId = ImageStore.imageIdOf(client, image);
    if (targetImageId == null || ImageRef.isFloating(tag)) {
      // the only step here that can take minutes, and the one a caller staring at a spinner
      // most needs to see named — a cold host pulls the whole image before anything moves
      log.info("upgrade of {}: pulling {}:{}", spec.name(), repository, tag);
      images.pull(host, repository, tag);
      targetImageId = ImageStore.imageIdOf(client, image);
    }
    // the image ids beside the tags: a floating tag moves under its own name, and
    // "latest -> latest" on its own does not say whether anything changed
    log.info("upgrading {} on {}: {} ({}) -> {} ({}), container {}",
        spec.name(), host.id(), spec.tag(), shortImage(spec.imageId()), tag,
        shortImage(targetImageId), shortId(spec.id()));
    if (tag.equals(spec.tag()) && targetImageId != null && targetImageId.equals(spec.imageId())
        && access.isEmpty()) {
      throw new ResourceConflictException("already running " + tag);
    }

    if (spec.wasRunning()) stopBeforeReplace(client, spec);

    String parkedName = ParkedContainerName.of(spec.name(), spec.id());

    String newContainerId = null;
    UpgradeResult result;
    // from before the rename until the parked original is gone or put back: the listing hides
    // a parked name either way, and only warns about one nobody is working on
    ParkedContainerName.park(parkedName);
    try {
      try {
        // inside the rollback guard: the container is already stopped by this point, so a
        // rename that fails (a leftover name from an earlier crashed upgrade, a daemon blip)
        // would otherwise leave the Agent down with nothing putting it back
        client.renameContainerCmd(spec.id()).withName(parkedName).exec();

        newContainerId = createReplacement(client, spec, image, access, framework.runtime());

        for (var network : spec.extraNetworks().entrySet()) {
          networks.connect(host, newContainerId, network.getKey(), network.getValue());
        }

        if (!spec.wasRunning()) {
          // a container someone deliberately parked comes back parked
          result = new UpgradeResult(spec.id(), newContainerId, spec.tag(), tag, false);
        } else {
          client.startContainerCmd(newContainerId).exec();
          // no seed profiles: they already exist in the reattached volume, and the
          // mc.profiles label is a stale record of the original deploy
          readiness.validate(host, client, newContainerId, framework, List.of());
          result = new UpgradeResult(spec.id(), newContainerId, spec.tag(), tag, true);
        }
      } catch (RuntimeException failure) {
        rollback(client, spec, newContainerId, failure);
        throw failure;
      }

      // Outside the guard: the replacement is created, started and validated, so the upgrade
      // has succeeded. Removing the parked original is cleanup — if it fails transiently,
      // rolling back would destroy a working new container and restart the old image.
      try {
        client.removeContainerCmd(spec.id()).withForce(true).exec();
      } catch (RuntimeException leftover) {
        log.warn("upgraded {} but could not remove the parked container {}: {}",
            spec.name(), parkedName, leftover.getMessage());
      }
    } finally {
      ParkedContainerName.release(parkedName);
    }
    log.info("upgraded {} {} ({}) -> {} ({}) on {} — container {} -> {}, {}{}",
        spec.name(), spec.tag(), shortImage(spec.imageId()), tag, shortImage(targetImageId),
        host.id(), shortId(spec.id()), shortId(newContainerId),
        result.running() ? "running" : "left stopped",
        access.isEmpty() ? "" : ", " + access.ports().size() + " port(s), " + access.env().size()
            + " variable(s), " + access.mounts().size() + " mount(s) added");
    return result;
  }

  /** An image id as a log line has room for: the first 12 hex digits, without the algorithm. */
  static String shortImage(String imageId) {
    if (imageId == null) return "?";
    String hex = imageId.startsWith("sha256:") ? imageId.substring(7) : imageId;
    return hex.substring(0, Math.min(12, hex.length()));
  }

  private static void stopBeforeReplace(DockerClient client, ManagedContainerSpec spec) {
    try {
      client.stopContainerCmd(spec.id()).withTimeout(10).exec();
    } catch (NotModifiedException alreadyStopped) {
      // raced with a manual stop — the desired state is what matters
    } catch (RuntimeException failedStop) {
      // The daemon may well have killed it before failing to answer, and an explicitly
      // stopped container is not covered by its restart policy — so without this the
      // Agent stays down indefinitely with nothing putting it back. Same exposure the
      // rename below was already pulled inside the guard for.
      try {
        client.startContainerCmd(spec.id()).exec();
      } catch (RuntimeException restore) {
        failedStop.addSuppressed(restore);
      }
      throw failedStop;
    }
  }

  private static String createReplacement(
      DockerClient client, ManagedContainerSpec spec, String image, HostAccess access,
      RuntimeSpec runtime) {
    List<Bind> binds = new ArrayList<>(spec.binds());
    for (HostAccess.Mount mount : access.mounts()) {
      binds.add(new Bind(mount.source(), new Volume(mount.target()),
          mount.readOnly() ? AccessMode.ro : AccessMode.rw));
    }
    HostConfig hostConfig = HostConfig.newHostConfig().withBinds(binds.toArray(new Bind[0]));
    if (spec.restartPolicy() != null) hostConfig.withRestartPolicy(spec.restartPolicy());
    if (spec.primaryNetwork() != null) hostConfig.withNetworkMode(spec.primaryNetwork());
    // an operator's own `-p` — the documented way to reach a webhook listener — is a create-time
    // setting, so it is gone for good if the replacement does not carry it
    Ports portBindings = publishedPorts(spec, access);
    if (portBindings != null) hostConfig.withPortBindings(portBindings);
    if (spec.publishAllPorts()) hostConfig.withPublishAllPorts(true);
    // Create-time like the ports above, and just as invisible when it goes missing: an
    // update that dropped the ceiling would leave the agent unbounded, and nothing about a
    // container running fine on a quiet afternoon would say so.
    if (spec.memory() != null && spec.memory() > 0) hostConfig.withMemory(spec.memory());
    if (spec.nanoCpus() != null && spec.nanoCpus() > 0) hostConfig.withNanoCPUs(spec.nanoCpus());
    // Unlike the ceilings, absent here means Docker's 64 MB default — which no operator chose
    // and which the vendor documents as too small for the browser tool — so the floor is
    // applied rather than carried.
    hostConfig.withShmSize(spec.shmSize() != null && spec.shmSize() > 0
        ? spec.shmSize() : ContainerResources.SHM_SIZE_BYTES);
    // Same rule for the host gateway alias: carried when present, added when not. It is how
    // a Linux container reaches an inference server on its host, and it costs nothing.
    Set<String> extraHosts = new LinkedHashSet<>(spec.extraHosts());
    extraHosts.add(HostAccess.HOST_GATEWAY);
    hostConfig.withExtraHosts(extraHosts.toArray(new String[0]));

    var create = client.createContainerCmd(image)
        .withName(spec.name())
        .withLabels(spec.labels())
        .withHostConfig(hostConfig);
    List<ExposedPort> exposed = new ArrayList<>(spec.exposedPorts());
    for (HostAccess.PortMapping port : access.ports()) {
      if (!exposed.contains(ExposedPort.tcp(port.containerPort()))) {
        exposed.add(ExposedPort.tcp(port.containerPort()));
      }
    }
    if (!exposed.isEmpty()) create.withExposedPorts(exposed);
    if (spec.cmd() != null) create.withCmd(spec.cmd());
    if (spec.entrypoint() != null) create.withEntrypoint(spec.entrypoint());
    if (spec.env() != null || !access.isEmpty()) {
      create.withEnv(access.environment(spec.env() == null ? List.of() : spec.env(), runtime));
    }
    if (spec.user() != null && !spec.user().isBlank()) create.withUser(spec.user());
    if (spec.workingDir() != null && !spec.workingDir().isBlank()) {
      create.withWorkingDir(spec.workingDir());
    }
    return create.exec().getId();
  }

  /**
   * The original's port bindings with the update's laid over them: a container port asked for
   * again is remapped rather than bound twice, since one host port per container port is what
   * the daemon would accept anyway. Null when neither side publishes anything, so a container
   * that had no mappings is recreated without a {@code PortBindings} block, as before.
   */
  private static Ports publishedPorts(ManagedContainerSpec spec, HostAccess access) {
    if (spec.portBindings() == null && access.ports().isEmpty()) return null;
    Ports merged = new Ports();
    if (spec.portBindings() != null) {
      spec.portBindings().getBindings().forEach((port, bindings) -> {
        boolean remapped = access.ports().stream()
            .anyMatch(p -> ExposedPort.tcp(p.containerPort()).equals(port));
        if (remapped || bindings == null) return;
        for (Ports.Binding binding : bindings) merged.bind(port, binding);
      });
    }
    for (HostAccess.PortMapping port : access.ports()) {
      merged.bind(ExposedPort.tcp(port.containerPort()),
          Ports.Binding.bindIpAndPort(port.bindIp(), port.hostPort()));
    }
    return merged;
  }

  /**
   * Restores the parked container after a failed upgrade. Best effort — never masks the cause.
   *
   * <p>The replacement must be confirmed gone before the original is started again. Both
   * containers were created from the same binds, so both mount the same managed data volume
   * at /opt/data and both run {@code gateway run}: starting the original while the
   * replacement survives puts two Hermes gateways on one profile tree.
   */
  private void rollback(
      DockerClient client, ManagedContainerSpec spec, String newContainerId,
      RuntimeException failure) {
    boolean replacementGone = true;
    if (newContainerId != null) {
      try {
        client.removeContainerCmd(newContainerId).withForce(true).exec();
      } catch (NotFoundException alreadyGone) {
        // nothing to undo
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
        replacementGone = !containerExists(client, newContainerId);
      }
    }

    try {
      client.renameContainerCmd(spec.id()).withName(spec.name()).exec();
    } catch (RuntimeException cleanup) {
      failure.addSuppressed(cleanup);
    }

    if (!replacementGone) {
      log.error("upgrade of {} failed and its replacement {} could not be removed — leaving the "
          + "original stopped rather than running two gateways against {}",
          spec.name(), newContainerId, spec.dataVolume());
      return;
    }
    if (spec.wasRunning()) {
      try {
        client.startContainerCmd(spec.id()).exec();
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
    }
  }

  /** Whether the daemon still knows this container, for deciding if a cleanup really landed. */
  private static boolean containerExists(DockerClient client, String containerId) {
    try {
      client.inspectContainerCmd(containerId).exec();
      return true;
    } catch (NotFoundException gone) {
      return false;
    } catch (RuntimeException unknown) {
      return true;   // cannot prove it is gone — assume the unsafe case
    }
  }
}
