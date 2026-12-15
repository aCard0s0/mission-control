package io.hermes.missioncontrol.web;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * The one shared secret in front of the dashboard, required on every controller and on the
 * terminal socket.
 *
 * <p>This process holds the Docker socket, so whoever can call it owns the host. Network
 * position is not a substitute: the agents it manages run on the same daemon, and a container
 * reaches a port published on the host's loopback through {@code host.docker.internal}.
 *
 * <p>A bearer header rather than a cookie. A cookie is scoped to a hostname and ignores the
 * port, so one set for {@code localhost:8080} is also sent to anything else on localhost,
 * a port published by an agent container included. The browser keeps this value in
 * {@code localStorage}, which is scoped to the full origin, and nothing is attached to a request
 * the dashboard did not make, so there is no CSRF surface either.
 */
@Component
public class AccessToken implements HandlerInterceptor, HandshakeInterceptor {

  /**
   * The subprotocol the server agrees to. A browser cannot set a header on a WebSocket, so the
   * token rides beside this one as {@code bearer.<token>}; naming this one back completes the
   * handshake without ever echoing the token.
   */
  public static final String SUBPROTOCOL = "mission-control";

  private static final String SUBPROTOCOL_TOKEN_PREFIX = "bearer.";
  private static final String HEADER_PREFIX = "Bearer ";

  /** Everything else needs the token. The launcher polls the first before anyone signs in, and
   *  the sign-in page itself loads the second. */
  private static final Set<Class<?>> PUBLIC =
      Set.of(HealthController.class, RuntimeConfigController.class);

  private final byte[] token;

  public AccessToken(@Value("${mc.auth-token:}") String token) {
    // the alphabet is what both a header and a WebSocket subprotocol can carry unescaped
    if (!token.matches("[A-Za-z0-9_-]{32,}")) {
      throw new IllegalStateException(
          "MC_AUTH_TOKEN must be set to at least 32 characters of A-Z a-z 0-9 _ - "
              + "(for example the output of: openssl rand -hex 32). ./mc generates one.");
    }
    this.token = token.getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Decides on the handler, not on the path. A path rule has to agree with Spring about what
   * {@code /%61pi//x;y} means, and a new controller outside {@code /api} would be open until
   * someone noticed; here it is closed the day it is added. What is not a controller method is
   * the SPA's static files and CORS preflights, which carry no credentials by definition.
   */
  @Override
  public boolean preHandle(@NonNull HttpServletRequest request,
      @NonNull HttpServletResponse response, @NonNull Object handler) throws IOException {
    if (!(handler instanceof HandlerMethod method)
        || PUBLIC.contains(method.getBeanType())
        // the container re-dispatching a failure it already decided on; not client-reachable
        || request.getDispatcherType() == DispatcherType.ERROR
        || matches(request.getHeader(HttpHeaders.AUTHORIZATION), HEADER_PREFIX)) {
      return true;
    }
    response.setStatus(HttpStatus.UNAUTHORIZED.value());
    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"access token required\"}");
    return false;
  }

  @Override
  public boolean beforeHandshake(@NonNull ServerHttpRequest request,
      @NonNull ServerHttpResponse response, @NonNull WebSocketHandler handler,
      @NonNull Map<String, Object> attributes) {
    boolean admitted = new WebSocketHttpHeaders(request.getHeaders()).getSecWebSocketProtocol()
        .stream().anyMatch(offered -> matches(offered, SUBPROTOCOL_TOKEN_PREFIX));
    if (!admitted) response.setStatusCode(HttpStatus.UNAUTHORIZED);
    return admitted;
  }

  @Override
  public void afterHandshake(@NonNull ServerHttpRequest request,
      @NonNull ServerHttpResponse response, @NonNull WebSocketHandler handler,
      Exception exception) { }

  private boolean matches(String credential, String prefix) {
    return credential != null && credential.startsWith(prefix) && MessageDigest.isEqual(
        token, credential.substring(prefix.length()).getBytes(StandardCharsets.UTF_8));
  }
}
