package io.hermes.missioncontrol.mcpendpoint;

import java.util.Locale;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.lang.NonNull;

/**
 * How much of the API {@code POST /mcp} opens, from {@code MC_MCP_MODE}.
 *
 * <p>{@code READ} exists because the token is all-or-nothing: whoever holds it owns the Docker
 * host. An agent that should look but not touch gets the same token and a server that refuses
 * every method but GET on its behalf.
 */
public enum McpMode {
  OFF, READ, FULL;

  /**
   * Parses the setting, case-insensitively. An unknown value is a startup failure rather than a
   * fallback: a typo in {@code read} that quietly became {@code full} would hand an agent the
   * write access the operator meant to withhold.
   */
  public static McpMode of(String value) {
    String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    for (McpMode mode : values()) {
      if (mode.name().equals(normalized)) return mode;
    }
    throw new IllegalStateException(
        "MC_MCP_MODE must be one of off, read, full — got '" + value + "'");
  }

  /**
   * Registers the endpoint unless the mode is {@code off}, so {@code off} is a real 404 rather
   * than a route that refuses. Also where the setting is validated: the condition is evaluated
   * on every startup whatever the value, while a bean that read it would not exist when off.
   */
  static class Enabled implements Condition {
    @Override
    public boolean matches(@NonNull ConditionContext context, @NonNull AnnotatedTypeMetadata metadata) {
      return of(context.getEnvironment().getProperty("mc.mcp.mode", "full")) != OFF;
    }
  }
}
