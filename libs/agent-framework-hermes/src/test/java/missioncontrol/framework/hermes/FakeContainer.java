package missioncontrol.framework.hermes;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import missioncontrol.framework.ContainerExec;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.ContainerExec.ExecResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A scriptable stand-in for the files inside a Hermes container.
 *
 * <p>Every collaborator in this package reaches the container through one seam — a shell
 * command as argv — so a fake that answers by inspecting that argv can serve all of them.
 * A test declares the filesystem it wants ({@code file}, {@code dir}) and a python or
 * {@code hermes} response ({@code onCommand}), rather than stubbing exec call by call in
 * order, which breaks the moment a collaborator adds a read.
 */
public final class FakeContainer {

  public static final DockerHostRef HOST = new DockerHostRef("dh-test", "unix:///var/run/docker.sock");
  public static final String CONTAINER = "c1";

  private final Map<String, String> files = new LinkedHashMap<>();
  private final List<String> dirs = new ArrayList<>();
  private final Map<String, ExecResult> commands = new LinkedHashMap<>();
  private final List<List<String>> executed = new ArrayList<>();
  /** What each exec was fed on stdin, by position in {@link #executed}; null when nothing. */
  private final List<byte[]> stdin = new ArrayList<>();
  private final ContainerExec dockerExec = mock(ContainerExec.class);

  public FakeContainer() {
    when(dockerExec.runAsUser(any(), anyString(), anyString(), any(), anyString(),
        anyBoolean(), anyBoolean(), any(Duration.class)))
        .thenAnswer(invocation -> answer(invocation.getArgument(3), null));
    when(dockerExec.runAsUser(any(), anyString(), anyString(), any(), anyString(),
        anyBoolean(), anyBoolean(), any(Duration.class), any()))
        .thenAnswer(invocation -> answer(invocation.getArgument(3), invocation.getArgument(8)));
  }

  /** A file present with this content. Its parent directories exist implicitly. */
  public FakeContainer file(String path, String content) {
    files.put(path, content);
    int slash = path.lastIndexOf('/');
    if (slash > 0) dir(path.substring(0, slash));
    return this;
  }

  public FakeContainer dir(String path) {
    if (!dirs.contains(path)) dirs.add(path);
    return this;
  }

  /**
   * Response for the first command whose script or arguments contain {@code marker} —
   * a {@code find}, a {@code python3 -c}, or a {@code hermes} sub-command.
   */
  public FakeContainer onCommand(String marker, String stdout) {
    return onCommand(marker, new ExecResult(0, stdout, ""));
  }

  public FakeContainer onCommand(String marker, ExecResult result) {
    commands.put(marker, result);
    return this;
  }

  HermesContainerFiles files() {
    return new HermesContainerFiles(dockerExec);
  }

  public ContainerExec dockerExec() {
    return dockerExec;
  }

  /** Every argv the collaborator under test ran, in order. */
  public List<List<String>> executed() {
    return List.copyOf(executed);
  }

  /** The stdin the exec at {@code index} of {@link #executed} was fed, or null. */
  byte[] stdinOf(int index) {
    return stdin.get(index);
  }

  private ExecResult answer(List<String> command, byte[] input) {
    executed.add(List.copyOf(command));
    stdin.add(input);
    String script = command.size() > 2 ? command.get(2) : "";
    String path = command.getLast();

    for (Map.Entry<String, ExecResult> scripted : commands.entrySet()) {
      if (command.stream().anyMatch(arg -> arg != null && arg.contains(scripted.getKey()))) {
        return scripted.getValue();
      }
    }
    if (script.startsWith("test -f")) {
      return new ExecResult(files.containsKey(path) ? 0 : 1, "", "");
    }
    if (script.startsWith("test -d")) {
      return new ExecResult(dirs.contains(path) ? 0 : 1, "", "");
    }
    if (script.startsWith("cat ")) {
      // cat … || true cannot tell an absent file from an empty one
      return new ExecResult(0, files.getOrDefault(path, ""), "");
    }
    if (script.startsWith("marker=")) {
      // the batched read: (…, "_", marker, path…), each body behind its own marker line
      String marker = command.get(4);
      StringBuilder out = new StringBuilder();
      for (String each : command.subList(5, command.size())) {
        out.append(marker).append(each).append('\n').append(files.getOrDefault(each, ""));
      }
      return new ExecResult(0, out.toString(), "");
    }
    return new ExecResult(0, "", "");
  }
}
