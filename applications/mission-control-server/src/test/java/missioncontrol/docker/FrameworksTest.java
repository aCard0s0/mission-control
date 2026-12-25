package missioncontrol.docker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import missioncontrol.config.AppProperties;
import missioncontrol.fleet.FrameworksController;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.Presentation;
import missioncontrol.framework.RuntimeSpec;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FrameworksTest {

  private static final AgentFramework HERMES = TestFrameworks.HERMES;
  private static final AgentFramework OTHER = other("other");

  private final DockerClients clients = mock(DockerClients.class, RETURNS_DEEP_STUBS);

  private static AgentFramework other(String id) {
    AgentFramework framework = mock(AgentFramework.class);
    when(framework.id()).thenReturn(id);
    when(framework.label()).thenReturn("Other");
    when(framework.capabilities()).thenReturn(Set.of(AgentFramework.Capability.LOGS));
    when(framework.presentation()).thenReturn(new Presentation(
        null, null, "A.md", "B.md", "c.json", false, List.of("acme"), true, null, "acme.log"));
    when(framework.runtime()).thenReturn(
        new RuntimeSpec("acme/other:stable", "/data", "acme", List.of("run"), List.of(), null, List.of()));
    return framework;
  }

  private Frameworks frameworks(Map<String, String> images) {
    return new Frameworks(List.of(HERMES, OTHER), props(images, "hermes"), clients);
  }

  private static AppProperties props(Map<String, String> images, String fallback) {
    return new AppProperties("", "unix:///sock", images, fallback, "hermes", "test", true);
  }

  @Test
  void theLabelDecidesThenTheImageThenTheDefault() {
    Frameworks subject = frameworks(Map.of("hermes", "nousresearch/hermes-agent"));

    assertThat(subject.of(Map.of(ManagedContainer.FRAMEWORK_LABEL, "other"), "nousresearch/hermes-agent:1"))
        .as("a label outranks the image: an operator may retag").isSameAs(OTHER);
    assertThat(subject.of(Map.of(), "acme/other:2")).isSameAs(OTHER);
    assertThat(subject.of((Map<String, String>) null, "docker.io/acme/other")).isSameAs(OTHER);
    assertThat(subject.of(Map.of(ManagedContainer.FRAMEWORK_LABEL, "gone"), "somebody/else"))
        .as("an unknown label and an unknown image leave only the default").isSameAs(HERMES);
    assertThat(subject.of(Map.of(), null)).isSameAs(HERMES);
    assertThat(subject.of(Map.of(), " ")).isSameAs(HERMES);
  }

  @Test
  void aContainerIsResolvedFromOneInspect() {
    Frameworks subject = frameworks(Map.of());
    DockerHostRef host = new DockerHostRef("dh-local", "unix:///sock");
    var inspect = clients.forUrl("unix:///sock").inspectContainerCmd("c1").exec();

    when(inspect.getConfig().getLabels()).thenReturn(Map.of(ManagedContainer.FRAMEWORK_LABEL, "other"));
    when(inspect.getConfig().getImage()).thenReturn("whatever");
    assertThat(subject.of(host, "c1")).isSameAs(OTHER);

    when(inspect.getConfig()).thenReturn(null);
    assertThat(subject.of(host, "c1")).isSameAs(HERMES);
  }

  @Test
  void aContainerThatIsNobodysAgentIsNotTheDefaultFrameworksWhenItMatters() {
    Frameworks subject = frameworks(Map.of());
    DockerHostRef host = new DockerHostRef("dh-local", "unix:///sock");
    var inspect = clients.forUrl("unix:///sock").inspectContainerCmd("c1").exec();
    when(inspect.getConfig().getLabels()).thenReturn(Map.of());
    when(inspect.getConfig().getImage()).thenReturn("postgres:17");

    assertThat(subject.of(host, "c1")).isSameAs(HERMES);
    assertThatThrownBy(() -> subject.require(host, "c1")).isInstanceOf(NoSuchElementException.class);

    when(inspect.getConfig().getImage()).thenReturn("acme/other:1");
    assertThat(subject.require(host, "c1")).isSameAs(OTHER);
  }

  @Test
  void aShortenedIdOrANameIsNotTheWholeId() {
    Frameworks subject = frameworks(Map.of());
    DockerHostRef host = new DockerHostRef("dh-local", "unix:///sock");
    when(clients.forUrl("unix:///sock").inspectContainerCmd("aa11").exec().getId()).thenReturn("aa11bb22");
    when(clients.forUrl("unix:///sock").inspectContainerCmd("aa11bb22").exec().getId()).thenReturn("aa11bb22");

    subject.requireFullId(host, "aa11bb22");
    assertThatThrownBy(() -> subject.requireFullId(host, "aa11")).hasMessageContaining("whole id");
  }

  @Test
  void theRepositoryIsTheOperatorsOrTheLibrarysAndBlankMeansNone() {
    Map<String, String> images = new HashMap<>();
    images.put("hermes", "registry.example/hermes:pinned");
    images.put("other", " ");
    Frameworks subject = frameworks(images);

    assertThat(subject.repository(HERMES)).as("a tag on the setting is stripped")
        .isEqualTo("registry.example/hermes");
    assertThat(subject.repository(OTHER)).isEmpty();
    assertThat(subject.byImage("acme/other")).as("a framework with no image matches no container").isNull();

    assertThat(frameworks(Map.of()).repository(OTHER)).isEqualTo("acme/other");
    assertThat(frameworks(null).repository(OTHER)).isEqualTo("acme/other");
  }

  @Test
  void aRequestNamesAFrameworkOrGetsTheDefault() {
    Frameworks subject = frameworks(Map.of());

    assertThat(subject.byId(null)).isSameAs(HERMES);
    assertThat(subject.byId(" ")).isSameAs(HERMES);
    assertThat(subject.byId("other")).isSameAs(OTHER);
    assertThatThrownBy(() -> subject.byId("nope"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nope");
  }

  @Test
  void aMisconfiguredRegistryFailsAtStartupNotAtTheFirstDeploy() {
    assertThatThrownBy(() -> new Frameworks(List.of(OTHER, other("other")), props(Map.of(), "other"), clients))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("share the id other");
    assertThatThrownBy(() -> new Frameworks(List.of(OTHER), props(Map.of(), "hermes"), clients))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("mc.default-framework");
  }

  @Test
  void hermesClaimsNoneOfTheSurfacesItHasNot() {
    assertThat(HERMES.files()).isNull();
    assertThat(HERMES.runs()).isNull();
    assertThat(HERMES.capabilities()).hasSize(11)
        .doesNotContain(AgentFramework.Capability.FILES, AgentFramework.Capability.RUNS);
  }

  @Test
  void theFrameworkListingSaysWhatEachCanDoAndWhichIsDefault() {
    var listed = new FrameworksController(frameworks(Map.of("hermes", "hermes/image"))).list();

    assertThat(listed).extracting(FrameworksController.FrameworkDto::id).containsExactly("hermes", "other");
    assertThat(listed.get(0).isDefault()).isTrue();
    assertThat(listed.get(0).image()).isEqualTo("hermes/image");
    assertThat(listed.get(1).isDefault()).isFalse();
    assertThat(listed.get(1).capabilities()).containsExactly(AgentFramework.Capability.LOGS);
    assertThat(listed.get(1).presentation().providers()).containsExactly("acme");
  }
}
