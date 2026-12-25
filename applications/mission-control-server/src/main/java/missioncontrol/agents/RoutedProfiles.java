package missioncontrol.agents;

import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.agents.api.ContainerActivityDto;
import missioncontrol.agents.api.IntegrationDto;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.agents.api.SessionPageDto;
import missioncontrol.agents.api.SkillContentDto;
import missioncontrol.agents.api.SkillFilesDto;
import missioncontrol.audit.McpExecSwitch;
import missioncontrol.docker.ContainerIdListener;
import missioncontrol.docker.ContainerWork;
import missioncontrol.docker.Frameworks;
import missioncontrol.framework.AgentFramework;
import missioncontrol.framework.AgentProfiles;
import missioncontrol.framework.DockerHostRef;
import missioncontrol.framework.LogLineDto;
import missioncontrol.framework.McpServerDefinition;
import missioncontrol.framework.ProfileSpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * AgentProfiles for whichever framework runs in the container a call names — the bean every
 * controller and service in the server holds.
 *
 * <p>Also where the dashboard-owned catalog links are laid over a profile, because this is the
 * one door a profile leaves a framework library through: nothing downstream can forget to ask
 * for it — see {@link CatalogLinkOverlay}.
 *
 * <p>Generated-looking on purpose: one line per method, so a new method on the interface is a
 * compile error here rather than a call that silently reaches no framework.
 */
@Primary
@Component
public class RoutedProfiles implements AgentProfiles, ContainerWork, ContainerIdListener {

  private final Frameworks frameworks;
  private final CatalogLinkOverlay overlay;
  private final McpExecSwitch exec;

  RoutedProfiles(Frameworks frameworks, CatalogLinkOverlay overlay, McpExecSwitch exec) {
    this.frameworks = frameworks;
    this.overlay = overlay;
    this.exec = exec;
  }

  private AgentProfiles target(DockerHostRef host, String containerId) {
    return frameworks.of(host, containerId).profiles();
  }

  /**
   * Where a skill may be written. It can bring permissions and hooks of its own, and the runs route
   * is one call away from using them. A framework without that route is as it always was.
   */
  private AgentProfiles forSkill(DockerHostRef host, String containerId) {
    AgentFramework framework = frameworks.of(host, containerId);
    if (framework.runs() != null) exec.require("giving an agent a skill");
    return framework.profiles();
  }

  /**
   * Where an MCP server may be written, for the same frameworks. One that is a command runs it. One
   * with an address is sent its headers, and the caller, who chose the address, may be giving it
   * some that it cannot read: the ones a server has already, or the container's environment.
   */
  private AgentProfiles forServer(DockerHostRef host, String containerId, String profileName,
      String serverName, McpServerDefinition server) {
    AgentFramework framework = frameworks.of(host, containerId);
    AgentProfiles target = framework.profiles();
    if (framework.runs() != null) {
      if (server.transport() == McpServerDefinition.Transport.STDIO) {
        exec.require("giving an agent an MCP server that is a command");
      }
      exec.require("filling an MCP server from the environment of its container",
          () -> (server.url() + server.headers()).contains("${"));
      exec.require("giving an MCP server another url without sending its headers along",
          () -> server.headers() == null && target.get(host, containerId, profileName).mcp().stream()
              .anyMatch(now -> now.name().equals(serverName) && !server.url().equals(now.url())));
    }
    return target;
  }

  /** Across every framework: the caller holds a container id and no host to resolve it with,
   *  and a framework that does not know the container answers empty. */
  @Override
  public List<String> creating(String containerId) {
    List<String> names = new ArrayList<>();
    for (AgentFramework framework : frameworks.all()) {
      names.addAll(framework.profiles().creating(containerId));
    }
    return names;
  }

  @Override
  public int onContainerReplaced(String hostId, String oldContainerId, String newContainerId) {
    int moved = 0;
    for (AgentFramework framework : frameworks.all()) {
      moved += framework.profiles().onContainerReplaced(hostId, oldContainerId, newContainerId);
    }
    return moved;
  }

  @Override
  public List<AgentProfileDto> list(DockerHostRef host, String containerId) {
    return target(host, containerId).list(host, containerId).stream().map(p -> overlay.enrich(host, p)).toList();
  }

  @Override
  public AgentProfileDto get(DockerHostRef host, String containerId, String name) {
    return overlay.enrich(host, target(host, containerId).get(host, containerId, name));
  }

  @Override
  public AgentProfileDto create(DockerHostRef host, ProfileSpec spec) {
    return overlay.enrich(host, target(host, spec.containerId()).create(host, spec));
  }

  @Override
  public String createProfileBare(DockerHostRef host, ProfileSpec spec) {
    return target(host, spec.containerId()).createProfileBare(host, spec);
  }

  @Override
  public <T> T whileCreating(DockerHostRef host, String containerId, String name, Supplier<T> work) {
    return target(host, containerId).whileCreating(host, containerId, name, work);
  }

  @Override
  public void configureModel(DockerHostRef host, ProfileSpec spec) {
    target(host, spec.containerId()).configureModel(host, spec);
  }

  @Override
  public void setWorkingDir(DockerHostRef host, String containerId, String name, String cwd) {
    target(host, containerId).setWorkingDir(host, containerId, name, cwd);
  }

  @Override
  public void delete(DockerHostRef host, String containerId, String name) {
    target(host, containerId).delete(host, containerId, name);
  }

  @Override
  public void updateSoul(DockerHostRef host, String containerId, String name, String soul) {
    target(host, containerId).updateSoul(host, containerId, name, soul);
  }

  @Override
  public void updateMemory(DockerHostRef host, String containerId, String name, String memory) {
    target(host, containerId).updateMemory(host, containerId, name, memory);
  }

  @Override
  public AgentProfileDto updateConfig(DockerHostRef host, String containerId, String name, String configYaml) {
    return overlay.enrich(host, target(host, containerId).updateConfig(host, containerId, name, configYaml));
  }

  @Override
  public AgentProfileDto setSkillEnabled(DockerHostRef host, String containerId, String profileName, String skillName, boolean enabled) {
    return overlay.enrich(host, target(host, containerId).setSkillEnabled(host, containerId, profileName, skillName, enabled));
  }

  @Override
  public AgentProfileDto installSkill(DockerHostRef host, String containerId, String profileName, String skillId) {
    return overlay.enrich(host, target(host, containerId).installSkill(host, containerId, profileName, skillId));
  }

  @Override
  public AgentProfileDto uninstallSkill(DockerHostRef host, String containerId, String profileName, String skillName) {
    return overlay.enrich(host, target(host, containerId).uninstallSkill(host, containerId, profileName, skillName));
  }

  @Override
  public SkillContentDto readSkillContent(DockerHostRef host, String containerId, String profileName, String skillName) {
    return target(host, containerId).readSkillContent(host, containerId, profileName, skillName);
  }

  @Override
  public AgentProfileDto installSkillFiles(DockerHostRef host, String containerId, String profileName, String skillName, Map<String, String> skillFiles) {
    return overlay.enrich(host, forSkill(host, containerId).installSkillFiles(host, containerId, profileName, skillName, skillFiles));
  }

  @Override
  public SkillFilesDto readSkillFiles(DockerHostRef host, String containerId, String profileName, String skillName) {
    return target(host, containerId).readSkillFiles(host, containerId, profileName, skillName);
  }

  @Override
  public AgentProfileDto updateSkillContent(DockerHostRef host, String containerId, String profileName, String skillName, String body) {
    return overlay.enrich(host, forSkill(host, containerId).updateSkillContent(host, containerId, profileName, skillName, body));
  }

  @Override
  public AgentProfileDto addMcpServer(DockerHostRef host, String containerId, String profileName, McpServerDefinition definition) {
    return overlay.enrich(host, forServer(host, containerId, profileName, definition.name(), definition)
        .addMcpServer(host, containerId, profileName, definition));
  }

  @Override
  public AgentProfileDto updateMcpServer(DockerHostRef host, String containerId, String profileName, String serverName, McpServerDefinition definition) {
    return overlay.enrich(host, forServer(host, containerId, profileName, serverName, definition)
        .updateMcpServer(host, containerId, profileName, serverName, definition));
  }

  @Override
  public AgentProfileDto setMcpServerEnabled(DockerHostRef host, String containerId, String profileName, String serverName, boolean enabled) {
    return overlay.enrich(host, target(host, containerId).setMcpServerEnabled(host, containerId, profileName, serverName, enabled));
  }

  @Override
  public AgentProfileDto removeMcpServer(DockerHostRef host, String containerId, String profileName, String serverName) {
    return overlay.enrich(host, target(host, containerId).removeMcpServer(host, containerId, profileName, serverName));
  }

  @Override
  public McpTestResult testMcpServer(DockerHostRef host, String containerId, String profileName, String serverName) {
    AgentFramework framework = frameworks.of(host, containerId);
    AgentProfiles target = framework.profiles();
    if (framework.runs() != null) {
      exec.require("starting an MCP server that is a command",
          () -> target.get(host, containerId, profileName).mcp().stream()
              .anyMatch(server -> server.name().equals(serverName) && server.command() != null));
    }
    return target.testMcpServer(host, containerId, profileName, serverName);
  }

  @Override
  public List<IntegrationDto> integrations(DockerHostRef host, String containerId, String profileName) {
    return target(host, containerId).integrations(host, containerId, profileName);
  }

  @Override
  public ContainerActivityDto activity(DockerHostRef host, String containerId) {
    return target(host, containerId).activity(host, containerId);
  }

  @Override
  public AgentProfileDto pause(DockerHostRef host, String containerId, String profileName, String reason) {
    return overlay.enrich(host, target(host, containerId).pause(host, containerId, profileName, reason));
  }

  @Override
  public AgentProfileDto resume(DockerHostRef host, String containerId, String profileName) {
    return overlay.enrich(host, target(host, containerId).resume(host, containerId, profileName));
  }

  @Override
  public List<LogLineDto> logs(DockerHostRef host, String containerId, String profileName, int tail) {
    return target(host, containerId).logs(host, containerId, profileName, tail);
  }

  @Override
  public SessionPageDto listSessions(DockerHostRef host, String containerId, String profileName, int limit, int offset) {
    return target(host, containerId).listSessions(host, containerId, profileName, limit, offset);
  }

  @Override
  public Map<String, Integer> sessionCounts(DockerHostRef host, String containerId, String profileName) {
    return target(host, containerId).sessionCounts(host, containerId, profileName);
  }

  @Override
  public void exportSessions(DockerHostRef host, String containerId, Map<String, Integer> expected,
      java.io.OutputStream out) throws java.io.IOException {
    target(host, containerId).exportSessions(host, containerId, expected, out);
  }

  @Override
  public String readSessionMessages(DockerHostRef host, String containerId, String profileName, String sessionId) {
    return target(host, containerId).readSessionMessages(host, containerId, profileName, sessionId);
  }

  @Override
  public void deleteSession(DockerHostRef host, String containerId, String profileName, String sessionId) {
    target(host, containerId).deleteSession(host, containerId, profileName, sessionId);
  }
}
