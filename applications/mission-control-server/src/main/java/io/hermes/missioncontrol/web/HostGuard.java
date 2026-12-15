package io.hermes.missioncontrol.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.util.PatternMatchUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses a request addressed to a name this dashboard is not served under.
 *
 * <p>That is what DNS rebinding looks like: a page on {@code evil.example} re-points its own name
 * at this machine, and from then on its requests are same-origin by every check that compares
 * {@code Origin} with {@code Host}, because both say {@code evil.example}. Only a list of the
 * real names tells them apart.
 *
 * <p>The list is the CORS one. Both answer "where is this app served from", and two settings
 * would be one that gets updated and one that does not. Loopback names are always admitted: a
 * page can only have one of those as its host by being served from this machine.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class HostGuard extends OncePerRequestFilter {

  private final String[] hosts;

  public HostGuard(@Value("${mc.cors-origins}") List<String> origins) {
    this.hosts = Stream.concat(
        Stream.of("localhost", "127.0.0.1", "[::1]"),
        origins.stream().map(HostGuard::hostOf)).toArray(String[]::new);
  }

  /** {@code https://mc.example:8443} → {@code mc.example}; a {@code *} in the name survives. */
  private static String hostOf(String origin) {
    return origin.trim().toLowerCase(Locale.ROOT)
        .replaceFirst("^[a-z]+://", "")
        .replaceFirst(":(\\d+|\\[[^]]*])$", "");
  }

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request,
      @NonNull HttpServletResponse response, @NonNull FilterChain chain)
      throws ServletException, IOException {
    if (PatternMatchUtils.simpleMatch(hosts, request.getServerName().toLowerCase(Locale.ROOT))) {
      chain.doFilter(request, response);
      return;
    }
    response.setStatus(HttpStatus.FORBIDDEN.value());
    response.setContentType("application/json");
    response.getWriter().write("{\"error\":\"this host name is not in MC_CORS_ORIGINS\"}");
  }
}
