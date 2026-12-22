package io.hermes.missioncontrol.docker;

/**
 * Naming of a container parked during an upgrade.
 *
 * <p>{@link ContainerUpgrader} mints these names and {@link ContainerInventory} filters them
 * out of the fleet view, so the suffix and the pattern that recognises it must agree — which
 * is why they live here rather than in either of those.
 */
final class ParkedContainerName {

  /** Suffix given to a container parked during an upgrade, until the new one is verified. */
  static final String UPGRADE_SUFFIX = "-mc-upgrade-";

  // ponytail: keyed by name alone, in this process. Two hosts upgrading same-named containers
  // at once share an entry, which only costs a warning; key by host if that ever matters.
  private static final java.util.Set<String> IN_FLIGHT =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  private ParkedContainerName() {}

  /** Marks a parked name as belonging to an upgrade that is still running here. */
  static void park(String parkedName) {
    IN_FLIGHT.add(parkedName);
  }

  static void release(String parkedName) {
    IN_FLIGHT.remove(parkedName);
  }

  /** True while the upgrade that parked this name has not finished — so not a leftover. */
  static boolean isInFlight(String name) {
    return IN_FLIGHT.contains(name);
  }

  static String of(String originalName, String containerId) {
    return originalName + UPGRADE_SUFFIX + shortToken(containerId);
  }

  /** True for a container parked mid-upgrade — visible only via the unfiltered listing. */
  static boolean isUpgradeLeftover(String name) {
    return name != null && name.matches(".*" + UPGRADE_SUFFIX + "[0-9a-f]{8}$");
  }

  private static String shortToken(String containerId) {
    return containerId == null || containerId.length() < 8
        ? "00000000" : containerId.substring(0, 8);
  }
}
