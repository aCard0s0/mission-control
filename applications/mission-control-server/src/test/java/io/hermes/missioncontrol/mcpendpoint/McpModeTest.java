package io.hermes.missioncontrol.mcpendpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ResourceLoader;

/**
 * {@code MC_MCP_MODE}: a typo must stop the server, never quietly widen what an agent may do.
 */
class McpModeTest {

  @Test
  void anUnknownValueFailsNamingTheSettingAndTheValue() {
    // 'readonly' silently becoming 'full' would hand an agent the writes the operator withheld
    for (String value : new String[] {"readonly", "ro", "on", "true", "", "  ", "fulll", "re ad"}) {
      IllegalStateException e = assertThrows(IllegalStateException.class, () -> McpMode.of(value), value);
      assertTrue(e.getMessage().contains("MC_MCP_MODE"), e.getMessage());
      assertTrue(e.getMessage().contains("'" + value + "'"), e.getMessage());
    }
  }

  @Test
  void aMissingValueFailsRatherThanDefaulting() {
    IllegalStateException e = assertThrows(IllegalStateException.class, () -> McpMode.of(null));
    assertTrue(e.getMessage().contains("MC_MCP_MODE"));
  }

  @Test
  void theThreeModesParseIgnoringCaseAndSurroundingSpace() {
    assertEquals(McpMode.OFF, McpMode.of("off"));
    assertEquals(McpMode.READ, McpMode.of("READ"));
    assertEquals(McpMode.FULL, McpMode.of("Full"));
    assertEquals(McpMode.READ, McpMode.of("  read\n"));
  }

  @Test
  void theEndpointIsRegisteredForReadAndFullInAnyCase() {
    for (String value : new String[] {"read", "full", "READ", "Full"}) {
      assertTrue(enabled(Map.of("mc.mcp.mode", value)), value);
    }
  }

  @Test
  void offRemovesTheEndpointSoItIsA404NotARefusingRoute() {
    assertFalse(enabled(Map.of("mc.mcp.mode", "off")));
    assertFalse(enabled(Map.of("mc.mcp.mode", "OFF")));
  }

  @Test
  void anUnsetModeDefaultsToFull() {
    assertTrue(enabled(Map.of()));
  }

  @Test
  void anInvalidModeFailsStartupEvenThoughTheConditionIsTheOnlyReader() {
    // the controller bean may not exist when off, so the condition is where a typo is caught
    assertThrows(IllegalStateException.class, () -> enabled(Map.of("mc.mcp.mode", "reed")));
  }

  private static boolean enabled(Map<String, Object> properties) {
    StandardEnvironment environment = new StandardEnvironment();
    environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
    return new McpMode.Enabled().matches(new Context(environment), null);
  }

  private record Context(Environment environment) implements ConditionContext {
    @Override public BeanDefinitionRegistry getRegistry() { return null; }
    @Override public ConfigurableListableBeanFactory getBeanFactory() { return null; }
    @Override public Environment getEnvironment() { return environment; }
    @Override public ResourceLoader getResourceLoader() { return null; }
    @Override public ClassLoader getClassLoader() { return null; }
  }
}
