package missioncontrol.framework;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;

/**
 * A directory of skills — {@code <name>/SKILL.md} and whatever sits beside it — and the one rule
 * that stops an operator-typed name from climbing out of it.
 */
public final class SkillFolder {

  /** How deep a skill's own files may nest — the bound a read uses as well as a write. */
  public static final int MAX_FILE_DEPTH = 3;

  private static final Pattern NAME = Pattern.compile(ProfileSpec.NAME_PATTERN);

  private SkillFolder() {}

  public static boolean isValidName(String name) {
    return name != null && NAME.matcher(name).matches();
  }

  public static String dir(String skillsDir, String skillName) {
    if (!isValidName(skillName)) throw new IllegalArgumentException("invalid skill name");
    return skillsDir + "/" + skillName;
  }

  /** One file inside a skill, every segment checked on its own so none can climb out. */
  public static String file(String skillsDir, String skillName, String relativePath) {
    if (relativePath == null || relativePath.isBlank()) {
      throw new IllegalArgumentException("missing skill file path");
    }
    String[] segments = relativePath.split("/", -1);
    if (segments.length > MAX_FILE_DEPTH) {
      throw new IllegalArgumentException(
          "skill file path is deeper than " + MAX_FILE_DEPTH + " segments: " + relativePath);
    }
    for (String segment : segments) {
      if (!isValidName(segment)) {
        throw new IllegalArgumentException("invalid skill file path: " + relativePath);
      }
    }
    return dir(skillsDir, skillName) + "/" + relativePath;
  }

  /** A skill's files by their path relative to it; unknown when it has no SKILL.md. */
  public static Map<String, String> read(
      ContainerFiles container, DockerHostRef host, String containerId, String skillsDir,
      String skillName) {
    String dir = dir(skillsDir, skillName);
    Map<String, String> files = new LinkedHashMap<>();
    container.readTree(host, containerId, List.of(dir), MAX_FILE_DEPTH, "*")
        .forEach((path, body) -> {
          // a file name with a newline in it — agents write these — reads back as two paths
          if (path.startsWith(dir + "/")) files.put(path.substring(dir.length() + 1), body);
        });
    if (!files.containsKey("SKILL.md")) {
      throw new NoSuchElementException("unknown skill: " + skillName);
    }
    return files;
  }

  /** Every path is checked before the first write, so a bad one writes nothing. */
  public static void write(
      ContainerFiles container, DockerHostRef host, String containerId, String skillsDir,
      String skillName, Map<String, String> skillFiles) {
    Map<String, String> targets = new LinkedHashMap<>();
    skillFiles.forEach((relative, body) -> targets.put(file(skillsDir, skillName, relative), body));
    targets.forEach((path, body) ->
        container.writeFile(host, containerId, path, body, "write skill file"));
  }

  /** One scalar out of a SKILL.md's YAML frontmatter; empty when there is none. */
  public static String frontmatter(String body, String field) {
    if (body == null || !body.startsWith("---")) return "";
    int end = body.indexOf("\n---", 3);
    if (end < 0) return "";
    for (String line : body.substring(3, end).split("\n")) {
      if (line.startsWith(field + ":")) {
        String value = line.substring(field.length() + 1).trim();
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
            || value.startsWith("'") && value.endsWith("'"))) {
          value = value.substring(1, value.length() - 1);
        }
        return value;
      }
    }
    return "";
  }
}
