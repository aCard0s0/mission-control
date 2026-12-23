package missioncontrol.framework;

import missioncontrol.agents.api.AgentProfileDto;
import missioncontrol.agents.api.ContainerActivityDto;
import missioncontrol.agents.api.IntegrationDto;
import missioncontrol.agents.api.McpTestResult;
import missioncontrol.agents.api.SessionPageDto;
import missioncontrol.agents.api.SkillContentDto;
import missioncontrol.agents.api.SkillFilesDto;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * A container's agent profiles: lifecycle, documents, skills, MCP entries, sessions.
 *
 * <p>The server speaks only this; each agent framework library implements it.
 */
public interface AgentProfiles {

  List<AgentProfileDto> list(DockerHostRef host, String containerId);

  AgentProfileDto get(DockerHostRef host, String containerId, String name);

  AgentProfileDto create(DockerHostRef host, ProfileSpec spec);

  String createProfileBare(DockerHostRef host, ProfileSpec spec);

  <T> T whileCreating(DockerHostRef host, String containerId, String name, Supplier<T> work);

  void configureModel(DockerHostRef host, ProfileSpec spec);

  void setWorkingDir(DockerHostRef host, String containerId, String name, String cwd);

  void delete(DockerHostRef host, String containerId, String name);

  void updateSoul(DockerHostRef host, String containerId, String name, String soul);

  void updateMemory(DockerHostRef host, String containerId, String name, String memory);

  AgentProfileDto updateConfig(DockerHostRef host, String containerId, String name, String configYaml);

  AgentProfileDto setSkillEnabled(DockerHostRef host, String containerId, String profileName, String skillName, boolean enabled);

  AgentProfileDto installSkill(DockerHostRef host, String containerId, String profileName, String skillId);

  AgentProfileDto uninstallSkill(DockerHostRef host, String containerId, String profileName, String skillName);

  SkillContentDto readSkillContent(DockerHostRef host, String containerId, String profileName, String skillName);

  AgentProfileDto installSkillFiles(DockerHostRef host, String containerId, String profileName, String skillName, Map<String, String> skillFiles);

  SkillFilesDto readSkillFiles(DockerHostRef host, String containerId, String profileName, String skillName);

  AgentProfileDto updateSkillContent(DockerHostRef host, String containerId, String profileName, String skillName, String body);

  AgentProfileDto addMcpServer(DockerHostRef host, String containerId, String profileName, McpServerDefinition definition);

  AgentProfileDto updateMcpServer(DockerHostRef host, String containerId, String profileName, String serverName, McpServerDefinition definition);

  AgentProfileDto setMcpServerEnabled(DockerHostRef host, String containerId, String profileName, String serverName, boolean enabled);

  AgentProfileDto removeMcpServer(DockerHostRef host, String containerId, String profileName, String serverName);

  McpTestResult testMcpServer(DockerHostRef host, String containerId, String profileName, String serverName);

  List<IntegrationDto> integrations(DockerHostRef host, String containerId, String profileName);

  ContainerActivityDto activity(DockerHostRef host, String containerId);

  AgentProfileDto pause(DockerHostRef host, String containerId, String profileName, String reason);

  AgentProfileDto resume(DockerHostRef host, String containerId, String profileName);

  List<LogLineDto> logs(DockerHostRef host, String containerId, String profileName, int tail);

  SessionPageDto listSessions(DockerHostRef host, String containerId, String profileName, int limit, int offset);

  /**
   * How many sessions an export of these profiles will carry — every profile in the container
   * when {@code profileName} is null. Insertion-ordered: it is the order the export writes in.
   */
  Map<String, Integer> sessionCounts(DockerHostRef host, String containerId, String profileName);

  /** Streams the sessions {@link #sessionCounts} counted, as NDJSON. */
  void exportSessions(DockerHostRef host, String containerId, Map<String, Integer> expected,
      java.io.OutputStream out) throws java.io.IOException;

  String readSessionMessages(DockerHostRef host, String containerId, String profileName, String sessionId);

  void deleteSession(DockerHostRef host, String containerId, String profileName, String sessionId);

  /** Profile names still being created in this container; empty when nothing is. */
  List<String> creating(String containerId);

  /** A container was recreated under a new id; move anything keyed on the old one. */
  default int onContainerReplaced(String hostId, String oldContainerId, String newContainerId) {
    return 0;
  }
}
