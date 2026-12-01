package com.smg.evidence;

import com.smg.ingest.gitlab.GitDiffSplit;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One AI_ELIGIBLE extraction part as stored: per file its deterministic facts (category and technologies) and the
 * new-side lines of its diff (number to raw line, context and added), plus the provenance of its object version.
 */
record Part(long resultId, long versionId, String extractorVersion, String inputFingerprint, String factsJson,
    Map<String, FileFacts> files, String projectRef, String externalId, int revision) {

  record FileFacts(Set<String> facts, Map<Integer, String> lines) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Pattern HUNK = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)");

  static Part load(JdbcClient jdbc, long resultId) {
    return jdbc.sql("SELECT r.object_version_id, r.extractor_version, r.input_fingerprint, r.facts_json, v.payload_json, "
        + "p.path_with_namespace, o.external_id, v.revision FROM extraction_result r "
        + "JOIN source_object_version v ON v.id = r.object_version_id JOIN source_object o ON o.id = v.source_object_id "
        + "JOIN gitlab_project p ON p.id = o.project_id WHERE r.id = ? AND r.decision = 'AI_ELIGIBLE'")
        .param(resultId).query((rs, n) -> new Part(resultId, rs.getLong(1), rs.getString(2), rs.getString(3),
            rs.getString(4), files(rs.getString(4), rs.getString(5)), rs.getString(6), rs.getString(7), rs.getInt(8)))
        .single();
  }

  /** True when at least one cited line is an added line: context lines alone earn no credit. */
  boolean adds(Finding f) {
    return IntStream.rangeClosed(f.lineFrom(), f.lineTo()).anyMatch(n -> files.get(f.path()).lines().get(n).startsWith("+"));
  }

  /** The cited added lines (no prefix, no comments) joined by newlines; the caller has checked that the span exists. */
  String span(Finding f) {
    Map<Integer, String> lines = files.get(f.path()).lines();
    return Code.uncommented(f.path(), IntStream.rangeClosed(f.lineFrom(), f.lineTo()).mapToObj(lines::get)
        .filter(l -> l.startsWith("+")).map(l -> l.substring(1)).collect(Collectors.joining("\n")));
  }

  /** All added lines of the part, comments removed, for checks that look beyond the span (for example configuration). */
  String text() {
    return files.entrySet().stream().map(e -> Code.uncommented(e.getKey(), e.getValue().lines().values().stream()
        .filter(l -> l.startsWith("+")).map(l -> l.substring(1)).collect(Collectors.joining("\n"))))
        .collect(Collectors.joining("\n"));
  }

  private static Map<String, FileFacts> files(String factsJson, String payload) {
    JsonNode tree = JSON.readTree(payload);
    Map<String, String> diffs = new HashMap<>();
    for (JsonNode c : tree.path("changes").path("changes")) {
      diffs.put(c.path("new_path").asString(), c.path("diff").asString(""));
    }
    diffs.putAll(GitDiffSplit.of(tree)); // the complete git diff replaces what GitLab truncated
    Map<String, FileFacts> files = new TreeMap<>();
    for (JsonNode f : JSON.readTree(factsJson).path("files")) {
      Set<String> facts = new TreeSet<>();
      facts.add(f.path("category").asString());
      f.path("technologies").forEach(t -> facts.add(t.asString()));
      String path = f.path("path").asString();
      files.put(path, new FileFacts(facts, lines(diffs.getOrDefault(path, ""))));
    }
    return files;
  }

  /** New-file line number to raw diff line; removed lines and "\ No newline" markers have no new-side number. */
  static Map<Integer, String> lines(String diff) {
    Map<Integer, String> out = new TreeMap<>();
    int n = 0;
    for (String line : diff.split("\n")) {
      Matcher m = HUNK.matcher(line);
      if (m.lookingAt()) {
        n = Integer.parseInt(m.group(1));
      } else if (!line.startsWith("-") && !line.startsWith("\\")) {
        out.put(n++, line);
      }
    }
    return out;
  }
}
