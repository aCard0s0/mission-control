package missioncontrol.audit;

import missioncontrol.agents.api.RedactedOverMcp;
import missioncontrol.errors.RefusedException;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * {@code MC_MCP_EXEC}: whether an agent on the MCP endpoint may run commands, change files, use
 * saved credentials and widen what another agent is allowed to do. Off unless the operator says
 * otherwise.
 *
 * <p>A guard rail, not a boundary. Whoever calls {@code /mcp} holds the token, and the token
 * opens the REST API and the web terminal directly. What this stops is the short way there: an
 * agent talked into something by text it read has these routes one tool call away.
 */
@Component
public class McpExecSwitch {

  private final boolean enabled;

  public McpExecSwitch(@Value("${mc.mcp.exec:false}") boolean enabled) {
    this.enabled = enabled;
  }

  /** @param what the start of the refusal, for example "running a command" */
  public void require(String what) {
    require(what, () -> true);
  }

  /** @param needed asked only of a call that would be refused, since the answer may take a look
   *                into the container */
  public void require(String what, BooleanSupplier needed) {
    if (enabled || !RedactedOverMcp.active() || !needed.getAsBoolean()) return;
    throw new RefusedException(HttpStatus.FORBIDDEN, what + " is switched off over MCP: the "
        + "operator turns it on with MC_MCP_EXEC=true. It works from the dashboard either way");
  }
}
