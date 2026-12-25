package missioncontrol.schedules;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.scheduling.support.CronExpression;

/** When a schedule is due: {@code every 30m}, or five-field cron in the server's time zone. */
record Timing(Duration every, CronExpression cron) {

  private static final Pattern EVERY = Pattern.compile("every\\s+(\\d{1,5})\\s*([mhd])");

  static Timing parse(String text) {
    String trimmed = text.trim();
    Matcher every = EVERY.matcher(trimmed);
    if (every.matches()) {
      long count = Long.parseLong(every.group(1));
      if (count > 0) {
        return new Timing(switch (every.group(2)) {
          case "m" -> Duration.ofMinutes(count);
          case "h" -> Duration.ofHours(count);
          default -> Duration.ofDays(count);
        }, null);
      }
    } else if (trimmed.split("\\s+").length == 5) {
      try {
        return new Timing(null, CronExpression.parse("0 " + trimmed));
      } catch (IllegalArgumentException invalid) {
        throw new IllegalArgumentException("not a cron expression: " + trimmed, invalid);
      }
    }
    throw new IllegalArgumentException(
        "schedule must be like \"every 30m\", \"every 2h\" or five-field cron, not: " + trimmed);
  }

  String kind() {
    return cron == null ? "interval" : "cron";
  }

  /** The first due time after {@code after}, or null. An interval counts from {@code anchor}, so
   *  that neither a late start nor a restart moves the ones that follow. */
  Long next(long anchor, long after, ZoneId zone) {
    if (cron == null) {
      long step = every.toMillis();
      return anchor + (Math.max(0, after - anchor) / step + 1) * step;
    }
    ZonedDateTime next = cron.next(Instant.ofEpochMilli(after).atZone(zone));
    return next == null ? null : next.toInstant().toEpochMilli();
  }
}
