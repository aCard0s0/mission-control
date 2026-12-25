package missioncontrol.terminal;

import java.time.Duration;
import missioncontrol.framework.AgentFramework;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Terminal session limits, bound from MC_TERMINAL_* environment variables via
 * application.yml placeholders. Each terminal is a live {@code docker exec}
 * stream holding JVM-side reader/writer threads, so these bounds keep abandoned
 * or runaway sessions from accumulating threads (the cause of the CPU runaway).
 *
 * <p>The compact constructor is where every default lives. {@code application.yml} names the
 * MC_TERMINAL_* variables and supplies no values, so an unset one arrives here as null and
 * defaults once — rather than being answered by a placeholder default that restated the same
 * number in a second file.
 *
 * @param maxSessions          global cap on concurrent terminals
 * @param maxSessionsPerClient per remote-address cap
 * @param idleTimeout          nothing typed, printed or kept on screen within this window → reap
 * @param sessionMaxLifetime   absolute lifetime ceiling → reap
 * @param heartbeatInterval    ping cadence / reaper tick
 * @param pongTimeout          no pong within this of the last ping → dead browser, reap
 * @param user                 container user the shell runs as; blank keeps Docker's default
 */
@ConfigurationProperties(prefix = "mc.terminal")
public record TerminalProperties(
    Integer maxSessions,
    Integer maxSessionsPerClient,
    Duration idleTimeout,
    Duration sessionMaxLifetime,
    Duration heartbeatInterval,
    Duration pongTimeout,
    String user) {

  public TerminalProperties {
    if (maxSessions == null) maxSessions = 50;
    if (maxSessionsPerClient == null) maxSessionsPerClient = 5;
    if (idleTimeout == null) idleTimeout = Duration.ofMinutes(30);
    if (sessionMaxLifetime == null) sessionMaxLifetime = Duration.ofHours(8);
    if (heartbeatInterval == null) heartbeatInterval = Duration.ofSeconds(30);
    if (pongTimeout == null) pongTimeout = Duration.ofSeconds(90);
    // user stays null when unset: the shell then runs as the container's framework says
    // (RuntimeSpec.execUser) — the user every other exec runs as, because a root shell
    // writing into the data volume leaves files the agent itself can no longer read.
    // MC_TERMINAL_USER= (empty) keeps Docker's default; a value overrides for every framework.
  }

  /** Who a shell or a command runs as in a container of this framework; blank is Docker's default. */
  public String userFor(AgentFramework framework) {
    return user != null ? user : framework.runtime().execUser();
  }
}
