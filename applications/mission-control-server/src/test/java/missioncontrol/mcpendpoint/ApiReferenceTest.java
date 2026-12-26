package missioncontrol.mcpendpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What {@code api_reference} answers: the bundled {@code docs/api.md} cut into sections, plus the
 * routes the server actually maps. Without these tests a renamed heading or a lost document
 * silently leaves an agent guessing at paths.
 */
class ApiReferenceTest {

  private static final String DOC = """
      # API

      Intro text.

      ## Access

      Send a bearer token.

      ## Containers

      GET /api/containers lists them.

      ## Webhooks

      POST /api/agents/x/webhooks creates one.
      """;

  private static final List<String> ROUTES =
      List.of("POST /api/webhooks", "GET /api/containers", "GET /api/containers", "GET /api/hosts");

  private final ApiReference reference = new ApiReference(DOC, () -> ROUTES);

  @Test
  void theOverviewIsThePreambleTheAccessSectionAndAnIndexOfTheRest() {
    for (String query : new String[] {null, "", "   "}) {
      String out = reference.lookup(query);

      assertTrue(out.startsWith("# API"), query);
      assertTrue(out.contains("Intro text."), query);
      assertTrue(out.contains("Send a bearer token."), query);
      assertTrue(out.contains("- Access\n"), query);
      assertTrue(out.contains("- Containers\n"), query);
      assertTrue(out.contains("- Webhooks\n"), query);
      // the overview points at the sections; it does not dump them
      assertFalse(out.contains("lists them"), query);
    }
  }

  @Test
  void theOverviewOfADocumentWithoutAnAccessSectionIsJustPreambleAndIndex() {
    String out = new ApiReference("# T\n\nhello\n\n## One\n\nbody\n", List::of).lookup(null);

    assertTrue(out.contains("hello"));
    assertTrue(out.contains("- One\n"));
    assertFalse(out.contains("body"));
  }

  @Test
  void aDocumentWithNoSectionsIsAllPreambleAndHasNoIndex() {
    String out = new ApiReference("just text\n", List::of).lookup(null);

    assertEquals("just text", out.strip());
    assertFalse(out.contains("Sections"));
  }

  @Test
  void aQueryMatchesSectionsIgnoringCaseAndSurroundingSpace() {
    String out = reference.lookup("  CONTAINERS ");

    assertTrue(out.contains("## Containers"));
    assertTrue(out.contains("GET /api/containers lists them."));
    assertFalse(out.contains("## Webhooks"));
  }

  @Test
  void aQueryOfSeveralWordsFindsWhatHoldsAllOfThemInAnyOrder() {
    // an agent asks "list containers", which is no substring of the document
    String out = reference.lookup("lists  CONTAINERS");

    assertTrue(out.contains("## Containers"), out);
    assertFalse(out.contains("## Webhooks"), out);
    assertFalse(out.contains("Nothing matches"), out);
  }

  @Test
  void whenNothingHoldsEveryWordAnyOfThemIsEnough() {
    // "restart" is nowhere; refusing the whole query for it would send the agent off guessing
    String out = reference.lookup("restart webhooks");

    assertTrue(out.contains("## Webhooks"), out);
    assertTrue(out.contains("POST /api/webhooks"), out);
    assertFalse(out.contains("## Containers"), out);
  }

  @Test
  void theMatchingRoutesComeBeforeTheSectionsThatCanBeCut() {
    String out = reference.lookup("containers");

    assertTrue(out.startsWith("## Live routes matching 'containers'\n\nGET /api/containers\n"), out);
    assertTrue(out.indexOf("## Live routes") < out.indexOf("## Containers"), out);
  }

  @Test
  void theOverviewListsEveryRouteSoMostCallsNeedNoSearch() {
    String out = reference.lookup(null);

    assertTrue(out.endsWith(
        "## Live routes\n\nGET /api/containers\nGET /api/hosts\nPOST /api/webhooks\n"), out);
  }

  @Test
  void aQueryMatchesTheBodyOfASectionNotJustItsTitle() {
    String out = reference.lookup("bearer");

    assertTrue(out.contains("## Access"));
    assertFalse(out.contains("## Containers"));
  }

  @Test
  void liveRoutesMatchingTheQueryAreListedSortedAndWithoutDuplicates() {
    String out = reference.lookup("/api/containers");

    assertTrue(out.contains("## Live routes matching '/api/containers'\n\nGET /api/containers\n"));
    // the route list alone: the sections now follow it, and one of them quotes the route
    String live = out.substring(0, out.indexOf("## Containers"));
    assertEquals(1, live.split("GET /api/containers", -1).length - 1, "duplicates collapsed");
  }

  @Test
  void aRouteTheDocumentLagsBehindIsStillFound() {
    // /api/hosts is mapped but not in the document: the live list is what keeps it reachable
    String out = reference.lookup("hosts");

    assertTrue(out.contains("## Live routes matching 'hosts'\n\nGET /api/hosts\n"));
    assertFalse(out.contains("Nothing matches"));
  }

  @Test
  void aQueryMatchingNothingSaysSoAndListsTheSections() {
    String out = reference.lookup("zzz");

    assertTrue(out.startsWith("Nothing matches 'zzz'."));
    assertTrue(out.contains("- Containers\n"));
    assertTrue(out.contains("- Webhooks\n"));
  }

  @Test
  void aBroadQueryIsCutAtTheCapWithANoteInsteadOfFillingTheContext() {
    String big = "needle " + "x".repeat(40_000);
    ApiReference reference = new ApiReference("# T\n\n## A\n" + big + "\n## B\n" + big + "\n", List::of);

    String out = reference.lookup("needle");

    assertTrue(out.contains("## A"));
    assertFalse(out.contains("## B"));
    assertTrue(out.contains("[more sections match but were cut at " + ApiReference.MAX_CHARS));
    assertTrue(out.length() < ApiReference.MAX_CHARS + 200);
  }

  @Test
  void aMissingDocumentStillServesTheLiveRoutesSortedAndDistinct() {
    ApiReference reference = new ApiReference(null, () -> ROUTES);

    String out = reference.lookup(null);

    assertTrue(out.startsWith("The API reference (docs/api.md) is not bundled"));
    assertTrue(out.endsWith("## Live routes\n\nGET /api/containers\nGET /api/hosts\nPOST /api/webhooks\n"), out);
  }

  @Test
  void aQueryAgainstAMissingDocumentSaysSoAndStillMatchesRoutes() {
    ApiReference reference = new ApiReference(null, () -> ROUTES);

    String hit = reference.lookup("hosts");
    String miss = reference.lookup("zzz");

    assertTrue(hit.startsWith("The API reference (docs/api.md) is not bundled"));
    assertTrue(hit.contains("GET /api/hosts"));
    assertTrue(miss.contains("Nothing matches 'zzz'."));
    assertFalse(miss.contains("Sections"), "there is no index without a document");
  }

  @Test
  void theRoutesAreReadOnEveryLookupNotCapturedAtConstruction() {
    List<String> routes = new java.util.ArrayList<>();
    ApiReference reference = new ApiReference(DOC, () -> routes);
    assertTrue(reference.lookup("late").contains("Nothing matches"));

    routes.add("GET /api/late");

    assertTrue(reference.lookup("late").contains("GET /api/late"));
  }

  @Test
  void aSectionTitledWithTheWordsComesBeforeOnesThatOnlyMentionThem() {
    // the answer is cut at a cap, and "write file" is mentioned all over the document
    ApiReference reference = new ApiReference("""
        # API
        ## Hosts
        write a file here
        ## File rules
        write them down
        ## Write a file
        the route
        """, List::of);

    String found = reference.lookup("write file");

    assertTrue(found.indexOf("## Write a file") < found.indexOf("## File rules"), found);
    assertTrue(found.indexOf("## File rules") < found.indexOf("## Hosts"), found);
  }

  @Test
  void everydayWordsFindTheRouteForThem() {
    ApiReference reference = ApiReference.bundled(List::of);
    Map.of("write file", "/files/content", "exec", "/exec`", "run command", "/exec`",
        "audit", "/api/audit", "run agent", "/runs`", "schedule", "/api/schedules`",
        "sign in", "auth login", "run settings", "/run-settings`").forEach((words, route) -> {
      String first = reference.lookup(words).split("\n## ", 3)[0];
      assertTrue(first.contains(route), words + " → " + first.lines().findFirst().orElse(""));
    });
  }

  @Test
  void theBundledDocumentIsTheRealApiMdAndItsSectionsAreFindable() {
    // build copies docs/api.md to mcp/api.md; a pom change that drops it leaves agents blind
    ApiReference bundled = ApiReference.bundled(List::of);

    String overview = bundled.lookup(null);
    String agents = bundled.lookup("Agents");

    assertTrue(overview.contains("Mission Control"), overview.substring(0, 200));
    assertTrue(overview.contains("## Access") || overview.contains("Authorization: Bearer"));
    assertTrue(overview.contains("- Containers"), "index lists the sections");
    assertTrue(agents.contains("## Agents"));
    assertFalse(agents.startsWith("The API reference"));
  }

  /** Words an operator uses, against the document that ships. */
  @Test
  void theBundledDocumentAnswersTheWordsPeopleUse() {
    ApiReference bundled = ApiReference.bundled(List::of);
    Map<String, String> wanted = Map.of(
        "permissions", "## Run settings",
        "run command", "## Exec",
        "write file", "## Files",
        "run agent", "## Headless runs",
        "schedule", "## Schedules",
        "signed in", "## Sign in",
        "test mcp", "/mcp/{serverName}/test",
        "logs", "/logs`");
    wanted.forEach((query, answer) ->
        assertTrue(bundled.lookup(query).contains(answer), query + " does not find " + answer));
  }
}
