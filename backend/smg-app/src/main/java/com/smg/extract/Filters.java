package com.smg.extract;

import static java.util.stream.Collectors.joining;

import com.smg.extract.ChangeSet.FileChange;
import com.smg.ingest.gitlab.GitLabCollector;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Drops files that carry no competency evidence before inference (PRD §18.2), each with a recorded reason. There is
 * no size filter, so small security config, design docs, reviews and test-only changes are never dropped for size.
 */
final class Filters {
  enum Reason { BINARY, PURE_RENAME, NO_CONTENT, LOCKFILE, GENERATED, FORMATTING_ONLY, DUPLICATE }

  private static final Set<String> LOCKFILES = Set.of("package-lock.json", "npm-shrinkwrap.json", "yarn.lock",
      "pnpm-lock.yaml", "gradle.lockfile", "Gemfile.lock", "poetry.lock", "Cargo.lock", "composer.lock", "go.sum");
  private static final Pattern MARKER = Pattern.compile("@Generated\\b|DO NOT EDIT");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");

  private final List<Pattern> generated;

  Filters(List<String> generatedGlobs) {
    generated = generatedGlobs.stream().map(Filters::glob).toList();
  }

  /** Why the file is dropped, or null to keep it. {@code seen} collects content fingerprints of kept files. */
  Reason reason(FileChange f, Set<String> seen) {
    if (f.diff().startsWith("Binary files ") || f.diff().contains("GIT binary patch")) {
      return Reason.BINARY;
    }
    if (f.lines() == 0) { // mode change, empty file or a diff GitLab cut (diff_complete records the cut)
      return f.renamed() ? Reason.PURE_RENAME : Reason.NO_CONTENT;
    }
    if (LOCKFILES.contains(f.path().substring(f.path().lastIndexOf('/') + 1))) {
      return Reason.LOCKFILE;
    }
    if (generated.stream().anyMatch(g -> g.matcher(f.path()).matches()) || MARKER.matcher(f.diff()).find()) {
      return Reason.GENERATED;
    }
    if (formattingOnly(f)) {
      return Reason.FORMATTING_ONLY;
    }
    String content = String.join("\n", f.minus()) + "\u0000" + String.join("\n", f.plus());
    return seen.add(GitLabCollector.digest("SHA-256", content)) ? null : Reason.DUPLICATE;
  }

  /** Same code on both sides ignoring all whitespace (reflow included) and the order of import lines. */
  private static boolean formattingOnly(FileChange f) {
    return squash(f.minus(), false).equals(squash(f.plus(), false))
        && squash(f.minus(), true).equals(squash(f.plus(), true));
  }

  private static String squash(List<String> lines, boolean imports) {
    Stream<String> s = lines.stream().filter(l -> l.strip().startsWith("import ") == imports)
        .map(l -> WHITESPACE.matcher(l).replaceAll(""));
    return (imports ? s.sorted() : s).collect(joining());
  }

  /** Path glob: {@code **}{@code /} any directories (or none), {@code **} anything, {@code *} and {@code ?} within one segment. */
  static Pattern glob(String glob) {
    StringBuilder re = new StringBuilder();
    for (int i = 0; i < glob.length(); i++) {
      if (glob.startsWith("**/", i)) {
        re.append("(?:.*/)?");
        i += 2;
      } else if (glob.startsWith("**", i)) {
        re.append(".*");
        i++;
      } else if (glob.charAt(i) == '*') {
        re.append("[^/]*");
      } else if (glob.charAt(i) == '?') {
        re.append("[^/]");
      } else {
        re.append(Pattern.quote(glob.substring(i, i + 1)));
      }
    }
    return Pattern.compile(re.toString());
  }
}
