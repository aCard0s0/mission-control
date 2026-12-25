package missioncontrol.mcpendpoint;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The {@code api_reference} tool: {@code docs/api.md} as sections, plus the routes this server
 * actually maps.
 *
 * <p>The document is the one humans read, bundled into the jar at build time, so there is no
 * second description of the API to drift from the first. The live route list is beside it
 * because the document can lag a route by a commit; the handler mapping cannot.
 */
public class ApiReference {

  /** Where the build puts {@code docs/api.md} (see the pom's resources). */
  static final String RESOURCE = "mcp/api.md";

  /** Keeps one broad query from filling the agent's context with the whole document. */
  static final int MAX_CHARS = 60_000;

  private static final String NOT_BUNDLED =
      "The API reference (docs/api.md) is not bundled in this build; only the live route list "
          + "is available.";

  private final String preamble;
  private final List<String> sections;
  private final Supplier<? extends Collection<String>> routes;

  /**
   * @param document the markdown, or null when it is not available
   * @param routes   the live routes as {@code METHOD /path}, read on every lookup
   */
  public ApiReference(String document, Supplier<? extends Collection<String>> routes) {
    this.routes = routes;
    List<String> parts = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    String head = null;
    if (document != null) {
      for (String line : document.split("\n", -1)) {
        if (line.startsWith("## ")) {
          if (head == null) head = current.toString();
          else parts.add(current.toString());
          current.setLength(0);
        }
        current.append(line).append('\n');
      }
      if (head == null) head = current.toString();
      else parts.add(current.toString());
    }
    this.preamble = head;
    this.sections = List.copyOf(parts);
  }

  /** The reference as the jar carries it; a build without the document still lists routes. */
  public static ApiReference bundled(Supplier<? extends Collection<String>> routes) {
    try (InputStream in = ApiReference.class.getClassLoader().getResourceAsStream(RESOURCE)) {
      return new ApiReference(
          in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8), routes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Answers one {@code api_reference} call.
   *
   * @param query null or blank for the overview: the preamble, the Access section, the index of
   *              section titles and every live route. Otherwise the routes and sections
   *              containing every word of it, ignoring case — or, when nothing holds them all,
   *              any of them: an agent asks "list containers", not a substring of the document.
   */
  public String lookup(String query) {
    if (query == null || query.isBlank()) return overview();

    List<String> terms = List.of(query.trim().toLowerCase(Locale.ROOT).split("\\s+"));
    List<String> liveRoutes = routes.get().stream().sorted().distinct().toList();
    boolean all = Stream.concat(sections.stream(), liveRoutes.stream())
        .anyMatch(text -> matches(text, terms, true));

    StringBuilder out = new StringBuilder();
    if (preamble == null) out.append(NOT_BUNDLED).append("\n\n");

    // routes first: they are the short answer, and the sections after them can be cut
    List<String> liveMatches = liveRoutes.stream().filter(r -> matches(r, terms, all)).toList();
    if (!liveMatches.isEmpty()) {
      out.append("## Live routes matching '").append(query.trim()).append("'\n\n");
      liveMatches.forEach(route -> out.append(route).append('\n'));
      out.append('\n');
    }

    // a section named after what was asked is the answer; the rest only mention it, and the cap
    // would otherwise be spent on whichever of those the document happens to start with
    List<String> best = sections.stream()
        .sorted(Comparator.comparingLong((String section) -> titleMatches(section, terms)).reversed())
        .toList();
    int matched = 0;
    for (String section : best) {
      if (!matches(section, terms, all)) continue;
      matched++;
      if (out.length() + section.length() > MAX_CHARS) {
        out.append("[more sections match but were cut at ").append(MAX_CHARS)
            .append(" characters — ask with a narrower query]\n\n");
        break;
      }
      out.append(section).append('\n');
    }

    if (matched == 0 && liveMatches.isEmpty()) {
      out.append("Nothing matches '").append(query.trim()).append("'.\n\n");
      appendIndex(out);
    }
    return out.toString();
  }

  private static long titleMatches(String section, List<String> terms) {
    String title = section.lines().findFirst().orElse("").toLowerCase(Locale.ROOT);
    return terms.stream().filter(title::contains).count();
  }

  private static boolean matches(String text, List<String> terms, boolean all) {
    String lower = text.toLowerCase(Locale.ROOT);
    return all ? terms.stream().allMatch(lower::contains) : terms.stream().anyMatch(lower::contains);
  }

  private String overview() {
    StringBuilder out = new StringBuilder();
    if (preamble == null) {
      out.append(NOT_BUNDLED).append("\n\n");
    } else {
      out.append(preamble);
      sections.stream().filter(s -> s.startsWith("## Access")).findFirst()
          .ifPresent(access -> out.append(access).append('\n'));
      appendIndex(out);
    }
    // every route, not just the titles: most paths can be called from this list alone, and an
    // agent that has to guess a search word for each one gives up or invents a path
    List<String> liveRoutes = routes.get().stream().sorted().distinct().toList();
    if (!liveRoutes.isEmpty()) {
      out.append("\n## Live routes\n\n");
      liveRoutes.forEach(route -> out.append(route).append('\n'));
    }
    return out.toString();
  }

  private void appendIndex(StringBuilder out) {
    if (sections.isEmpty()) return;
    out.append("Sections — call api_reference again with a word from a title, a path such as "
        + "/api/agents, or any term to read the matching sections in full:\n\n");
    for (String section : sections) {
      out.append("- ").append(section.lines().findFirst().orElse("").substring(3)).append('\n');
    }
  }
}
