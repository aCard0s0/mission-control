package missioncontrol.framework;

import java.util.List;

/**
 * What the server has to know about a framework's container image to deploy, upgrade and exec
 * into one — and nothing about what runs inside it.
 *
 * @param defaultImage     image repository used when the operator configured none
 * @param dataMount        where the managed data volume is mounted
 * @param execUser         the user every exec and terminal runs as, so files stay readable by
 *                         the framework's own processes
 * @param gatewayCommand   the long-running container's command; empty keeps the image's own
 * @param reservedMounts   container paths an operator mount may not shadow, the data mount aside
 * @param writeSafeRootEnv the variable naming the directories the agent may write to, widened
 *                         over an operator's writable mounts; null when the framework has none
 * @param releaseProbe     argv printing the framework release baked into the image; empty
 *                         when it cannot say
 */
public record RuntimeSpec(
    String defaultImage,
    String dataMount,
    String execUser,
    List<String> gatewayCommand,
    List<String> reservedMounts,
    String writeSafeRootEnv,
    List<String> releaseProbe) {
}
