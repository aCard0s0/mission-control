package io.hermes.missioncontrol.agents.api;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import java.io.IOException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Writes a string as {@code null} when the response is going back through the MCP gateway.
 *
 * <p>On {@link AgentProfileDto#configYaml()}: the raw {@code config.yaml} carries MCP header and
 * environment values in cleartext — an operator's inline ones, and the catalog's and templates'
 * stored secrets, which connecting decrypts into the file. The dashboard has to round-trip the
 * document, so it cannot be masked in place; an agent's context has no use for it and keeps
 * whatever it is shown. A stock profile's file is also ~125 KB, more than a tool result holds.
 *
 * <p>Decided when the value is written rather than where the profile is read: about twenty routes
 * return a profile, some nested in another record, and serialization is the one point they share
 * that always runs on the request's own thread.
 */
public class OmittedOverMcp extends JsonSerializer<String> {

  /** Set by {@code ApiGateway} on every loopback request. A caller of {@code api_call} supplies
   *  a method, path, query and body, never a header, so it cannot leave this one off. */
  public static final String HEADER = "X-MC-Via-Mcp";

  @Override
  public void serialize(String value, JsonGenerator out, SerializerProvider provider)
      throws IOException {
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request
        && request.getRequest().getHeader(HEADER) != null) {
      out.writeNull();
    } else {
      out.writeString(value);
    }
  }
}
