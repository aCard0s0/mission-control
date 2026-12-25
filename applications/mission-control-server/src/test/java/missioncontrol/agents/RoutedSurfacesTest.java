package missioncontrol.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import missioncontrol.audit.McpExecSwitch;
import missioncontrol.schedules.ScheduledCron;
import missioncontrol.framework.AgentRuns;
import missioncontrol.docker.Frameworks;
import missioncontrol.agents.api.RunDto;
import missioncontrol.agents.api.RunRequest;
import missioncontrol.framework.AgentCron;
import missioncontrol.framework.AgentFiles;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.AgentSetup;
import missioncontrol.framework.AgentWebhooks;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.support.FakeRuns;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The routers are one line per method, which is exactly the shape a copy-paste slip hides in: a
 * method that delegates to its neighbour, or drops an argument, compiles. So every method of
 * every surface is called once and must land on the same method of the framework's own surface
 * with the same arguments.
 */
class RoutedSurfacesTest {

  private final AgentFramework framework = mock(AgentFramework.class);
  private final Frameworks frameworks = mock(Frameworks.class);
  private final ScheduledCron scheduled = mock(ScheduledCron.class);

  RoutedSurfacesTest() {
    when(framework.label()).thenReturn("Acme");
    when(frameworks.of(any(), any())).thenReturn(framework);
    when(frameworks.all()).thenReturn(List.of(framework));
  }

  @Test
  void everyProfileCallReachesTheContainersFramework() throws Exception {
    AgentProfiles target = mock(AgentProfiles.class);
    when(framework.profiles()).thenReturn(target);
    assertEveryMethodDelegates(
        AgentProfiles.class, new RoutedProfiles(frameworks, mock(CatalogLinkOverlay.class), new McpExecSwitch(false)), target);
  }

  @Test
  void everySetupCronAndWebhookCallReachesTheContainersFramework() throws Exception {
    AgentSetup setup = mock(AgentSetup.class);
    AgentCron cron = mock(AgentCron.class);
    AgentWebhooks webhooks = mock(AgentWebhooks.class);
    when(framework.setup()).thenReturn(setup);
    when(framework.cron()).thenReturn(cron);
    when(framework.webhooks()).thenReturn(webhooks);

    assertEveryMethodDelegates(AgentSetup.class, new RoutedSetup(frameworks), setup);
    assertEveryMethodDelegates(AgentCron.class, new RoutedCron(frameworks, scheduled), cron);
    assertEveryMethodDelegates(AgentWebhooks.class, new RoutedWebhooks(frameworks), webhooks);
  }

  @Test
  void aSurfaceTheFrameworkLacksIsRefusedByNameRatherThanANullPointer() {
    // the mock framework answers null for all three, which is what "not implemented" looks like
    assertUnsupported(AgentSetup.class, new RoutedSetup(frameworks));
    assertUnsupported(AgentCron.class, new RoutedCron(frameworks, scheduled));
    assertUnsupported(AgentWebhooks.class, new RoutedWebhooks(frameworks));
  }

  @Test
  void aFrameworkThatRunsItsAgentsButKeepsNoJobsGetsTheServersOwn() throws Exception {
    when(framework.runs()).thenReturn(mock(AgentRuns.class));
    assertEveryMethodDelegates(AgentCron.class, new RoutedCron(frameworks, scheduled), scheduled);
  }

  @Test
  void theSharedFilesAreTheContainersOwnAndSoIsWhetherAnAgentIsBusy() throws Exception {
    DockerHostRef host = new DockerHostRef("dh", "unix:///sock");
    when(frameworks.require(any(), any())).thenReturn(framework);
    assertThatThrownBy(() -> new RoutedFiles(frameworks).list(host, "c1", ""))
        .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("Acme");
    AgentFiles files = mock(AgentFiles.class);
    when(framework.files()).thenReturn(files);
    assertEveryMethodDelegates(AgentFiles.class, new RoutedFiles(frameworks), files);

    RoutedRuns routed = new RoutedRuns(frameworks);
    assertThat(routed.busy(host, "c1", "ops")).as("nothing to run").isFalse();
    FakeRuns runs = new FakeRuns("ops");
    when(framework.runs()).thenReturn(runs);
    assertThat(routed.busy(host, "c1", "ops")).isFalse();
    runs.start(host, "c1", "ops", "r1", new RunRequest("x", null, null, null, null, null, null));
    assertThat(routed.busy(host, "c1", "ops")).isTrue();
    runs.end("ops", RunDto.Status.ok);
    assertThat(routed.busy(host, "c1", "ops")).isFalse();
  }

  private static <T> void assertEveryMethodDelegates(Class<T> surface, T routed, T target)
      throws Exception {
    for (Method method : surface.getMethods()) {
      if (Modifier.isStatic(method.getModifiers())) continue;
      Object[] args = arguments(method);
      method.invoke(routed, args);
      // verify(target).<same method>(<same instances>): a wrong delegate or a dropped argument fails here
      method.invoke(verify(target), args);
    }
  }

  private static <T> void assertUnsupported(Class<T> surface, T routed) {
    for (Method method : surface.getMethods()) {
      if (Modifier.isStatic(method.getModifiers())) continue;
      assertThatThrownBy(() -> method.invoke(routed, arguments(method)))
          .isInstanceOf(InvocationTargetException.class)
          .cause()
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageStartingWith("Acme agents have no");
    }
    assertThat(surface.getMethods()).isNotEmpty();
  }

  private static Object[] arguments(Method method) {
    Class<?>[] types = method.getParameterTypes();
    Object[] args = new Object[types.length];
    for (int i = 0; i < types.length; i++) {
      Class<?> type = types[i];
      if (type == boolean.class) args[i] = true;
      else if (type == int.class) args[i] = 7 + i;
      else if (type == long.class) args[i] = 7L + i;
      else if (type == String.class) args[i] = "arg" + i;
      else if (type == byte[].class) args[i] = new byte[] {1};
      else args[i] = mock(type);
    }
    return args;
  }
}
