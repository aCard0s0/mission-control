package missioncontrol.agents.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;

/**
 * The request body for creating or replacing an agent's MCP server.
 *
 * <p>Only ever a wire shape. Internal callers — the template applier, the catalog materializer —
 * once built one to reach the domain, which meant the bean-validation annotations here described
 * a contract those paths never ran.
 * {@code McpServerDefinition} is what the domain takes now, and
 * {@code McpServerDefinition.from} is the one place this record is read.
 */
public record AddMcpServerRequest(
    @NotBlank String name,
    @NotBlank String transport,
    String url,
    String command,
    String args,
    Boolean enabled,
    /** null means "not edited", an empty map explicitly clears headers. */
    Map<String, String> headers,
    /** null means "not edited", an empty map explicitly clears stdio env. */
    Map<String, String> environment,
    /** Headers, or stdio env, to fill from saved credentials. Resolved in the controller, which
     *  passes on a request holding the values in {@code headers} or {@code environment}. */
    @Size(max = 20) List<@Valid McpCredentialRef> credentials) {

  /** A request whose values are all in it. */
  public AddMcpServerRequest(String name, String transport, String url, String command, String args,
      Boolean enabled, Map<String, String> headers, Map<String, String> environment) {
    this(name, transport, url, command, args, enabled, headers, environment, null);
  }
}
