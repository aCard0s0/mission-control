package missioncontrol.docker;

import missioncontrol.config.AppProperties;

/**
 * Builds the Docker collaborator graph the way Spring does, for tests that drive a whole
 * operation through {@link DockerGateway}.
 *
 * <p>Tests aimed at one collaborator construct it directly — its own factory below keeps
 * that a one-liner without pulling in the rest of the graph.
 */
final class DockerWiring {

  private DockerWiring() {}

  static ImageStore images(DockerClients clients, AppProperties props) {
    return new ImageStore(clients, TestFrameworks.of(clients, props));
  }

  static ContainerInventory inventory(
      DockerClients clients, AppProperties props, DockerExecService dockerExec) {
    return new ContainerInventory(clients, props, TestFrameworks.of(clients, props), dockerExec);
  }

  static ContainerDeployer deployer(
      DockerClients clients, AppProperties props, DockerExecService dockerExec) {
    return new ContainerDeployer(
        clients, images(clients, props), new DeploymentReadiness(dockerExec));
  }

  static DockerGateway gateway(
      DockerClients clients, AppProperties props, DockerExecService dockerExec) {
    Frameworks frameworks = TestFrameworks.of(clients, props);
    ImageStore images = new ImageStore(clients, frameworks);
    DeploymentReadiness readiness = new DeploymentReadiness(dockerExec);
    DockerNetworks networks = new DockerNetworks(clients);
    return new DockerGateway(
        new ContainerInventory(clients, props, frameworks, dockerExec),
        new ContainerStatsReader(clients),
        new ContainerStatsStreams(clients),
        new ContainerLogReader(clients),
        networks,
        images,
        new ContainerDeployer(clients, images, readiness),
        new ContainerUpgrader(clients, frameworks, images, readiness, networks),
        new ContainerLifecycle(clients, java.util.List.of()));
  }
}
