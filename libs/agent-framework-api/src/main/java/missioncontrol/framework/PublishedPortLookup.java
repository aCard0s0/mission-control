package missioncontrol.framework;

import java.util.Set;

/** Which container ports the daemon publishes on the host — asked of the server, which owns the daemon. */
public interface PublishedPortLookup {

  Set<Integer> of(DockerHostRef host, String containerId);
}
