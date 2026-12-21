package io.hermes.missioncontrol.agents.api;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

/**
 * Writes a profile's {@code config.yaml} without its secrets or its comments when the response
 * is going back through the MCP gateway.
 *
 * <p>On {@link AgentProfileDto#configYaml()}: the raw file carries MCP header and environment
 * values in cleartext — an operator's inline ones, and the catalog's and templates' stored
 * secrets, which connecting decrypts into the file. The dashboard has to round-trip the document,
 * so it gets it untouched; an agent's context keeps whatever it is shown. The comments go because
 * a stock file is ~125 KB of them, more than a tool result holds.
 *
 * <p>Decided when the value is written rather than where the profile is read: about twenty routes
 * return a profile, some nested in another record, and serialization is the one point they share
 * that always runs on the request's own thread.
 */
public class RedactedOverMcp extends JsonSerializer<String> {

  /** Set by {@code ApiGateway} on every loopback request. A caller of {@code api_call} supplies
   *  a method, path, query and body, never a header, so it cannot leave this one off. */
  public static final String HEADER = "X-MC-Via-Mcp";

  /** What stands where a secret was. Distinctive on purpose: {@code ApiGateway} refuses a write
   *  whose body carries it, so that a document read here is never saved over the real values. */
  public static final String PLACEHOLDER = "<redacted-by-mission-control>";

  /** Every value under one of these is a credential or may be: a header, a process environment. */
  private static final Set<String> SECRET_BLOCKS = Set.of("headers", "env", "environment");

  // ponytail: secrets are found by where they sit and what their key is called. One under a key
  // that says nothing (`extra: {x: sk-...}`) or inside an `args` list is not seen. The upgrade
  // path is matching the values themselves against what the catalog and .env hold.
  private static final Pattern SECRET_KEY = Pattern.compile(
      "secret|password|passwd|api[_-]?key|authorization|bearer|credential|private[_-]?key|cookie|token$",
      Pattern.CASE_INSENSITIVE);

  /** {@code ${NAME}}: a pointer to a secret kept elsewhere, and the useful thing to be shown. */
  private static final Pattern ENV_REFERENCE = Pattern.compile("\\$\\{[^}]+}");

  private static final Pattern URL_CREDENTIALS = Pattern.compile("(?<=://)[^/@\\s]+@");

  @Override
  public void serialize(String value, JsonGenerator out, SerializerProvider provider)
      throws IOException {
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request
        && request.getRequest().getHeader(HEADER) != null) {
      String redacted = redact(value);
      if (redacted == null) out.writeNull();
      else out.writeString(redacted);
    } else {
      out.writeString(value);
    }
  }

  /**
   * The document re-rendered from its parsed form, secrets replaced. Null when it does not parse
   * as a mapping: a file that cannot be understood cannot be shown to be free of secrets.
   */
  static String redact(String yamlText) {
    Object root;
    try {
      root = new Yaml(new SafeConstructor(new LoaderOptions())).load(yamlText);
    } catch (RuntimeException e) {
      return null;
    }
    if (!(root instanceof Map<?, ?>)) return null;
    DumperOptions block = new DumperOptions();
    block.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
    return new Yaml(new SafeConstructor(new LoaderOptions()), new Representer(block), block)
        .dump(clean(null, root, false));
  }

  private static Object clean(String key, Object node, boolean secretBlock) {
    if (node instanceof Map<?, ?> map) {
      Map<Object, Object> out = new java.util.LinkedHashMap<>();
      map.forEach((k, v) -> {
        String name = String.valueOf(k);
        out.put(k, clean(name, v, secretBlock || SECRET_BLOCKS.contains(name.toLowerCase())));
      });
      return out;
    }
    if (node instanceof List<?> list) {
      return list.stream().map(item -> clean(key, item, secretBlock)).toList();
    }
    if (!(node instanceof String text) || text.isBlank()) return node;
    if (ENV_REFERENCE.matcher(text).matches()) return text;
    if (secretBlock || (key != null && SECRET_KEY.matcher(key).find())) return PLACEHOLDER;
    return URL_CREDENTIALS.matcher(text).replaceAll(PLACEHOLDER + "@");
  }
}
