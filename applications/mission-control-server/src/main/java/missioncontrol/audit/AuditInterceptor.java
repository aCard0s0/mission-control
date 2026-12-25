package missioncontrol.audit;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import missioncontrol.agents.api.RedactedOverMcp;
import missioncontrol.errors.RefusedException;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/** Holds {@link Audited} routes to {@link McpExecSwitch}, and records each call with its outcome. */
@Component
public class AuditInterceptor implements HandlerInterceptor {

  /** What names the target, outermost first. */
  private static final List<String> TARGET = List.of("hostId", "containerId", "id", "name");

  private final AuditLog log;
  private final McpExecSwitch exec;

  AuditInterceptor(AuditLog log, McpExecSwitch exec) {
    this.log = log;
    this.exec = exec;
  }

  private static Audited audited(HttpServletRequest request, Object handler) {
    return handler instanceof HandlerMethod method && request.getDispatcherType() != DispatcherType.ERROR
        ? method.getMethodAnnotation(Audited.class) : null;
  }

  @Override
  public boolean preHandle(@NonNull HttpServletRequest request,
      @NonNull HttpServletResponse response, @NonNull Object handler) {
    Audited audited = audited(request, handler);
    if (audited == null || !audited.needsMcpExec()) return true;
    try {
      exec.require("this route");
    } catch (RefusedException refused) {
      // afterCompletion is not called for an interceptor that did not let the request through
      record(request, refused.status().value());
      throw refused;
    }
    return true;
  }

  @Override
  public void afterCompletion(@NonNull HttpServletRequest request,
      @NonNull HttpServletResponse response, @NonNull Object handler, Exception unhandled) {
    if (audited(request, handler) != null) {
      record(request, unhandled == null ? response.getStatus() : 500);
    }
  }

  private void record(HttpServletRequest request, int status) {
    log.record(
        request.getHeader(RedactedOverMcp.HEADER) == null ? "rest" : "mcp",
        target(request),
        request.getMethod() + " " + request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),
        Objects.toString(request.getAttribute(AuditLog.DETAIL), null),
        String.valueOf(status));
  }

  private static String target(HttpServletRequest request) {
    Object named = request.getAttribute(AuditLog.TARGET);
    if (named != null) return named.toString();
    Map<?, ?> path = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)
        instanceof Map<?, ?> variables ? variables : Map.of();
    return Stream.of(TARGET.toArray()).map(path::get).filter(Objects::nonNull)
        .map(Object::toString).collect(Collectors.joining("/"));
  }
}
