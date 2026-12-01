package com.smg.extract;

import static com.smg.ingest.gitlab.GitLabCollector.digest;

import com.smg.extract.ChangeSet.FileChange;
import com.smg.extract.ChangeSet.Review;
import com.smg.extract.Detectors.Category;
import com.smg.extract.Filters.Reason;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Deterministic extraction of one MR version (PRD §18.2, DRD §37): builds the change set, filters files with reasons,
 * detects technologies, decomposes large MRs by directory and decides eligibility per part. Results are written once
 * per extractor version and never updated (invariant 12); a new version appends. Caller supplies the transaction.
 */
@Component
@EnableConfigurationProperties(ExtractionProperties.class)
public class Extractor {
  /** Bump when detector, filter or decision logic changes. */
  static final String RULES_VERSION = "1.0.0";
  private static final int CHARS_PER_TOKEN = 4; // shortcut: rough ratio, replace with the P0 benchmark's measured one

  public enum Decision { SKIP, DETERMINISTIC_ONLY, AI_ELIGIBLE }

  record Outcome(Decision decision, List<String> skipReasons, int promptTokens) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcClient jdbc;
  private final Filters filters;
  private final int maxPartLines;
  private final String version;

  Extractor(JdbcClient jdbc, ExtractionProperties props) {
    this.jdbc = jdbc;
    this.filters = new Filters(props.generatedGlobs());
    this.maxPartLines = props.maxPartLines();
    this.version = RULES_VERSION + "-" + digest("SHA-256", props.maxPartLines() + "\n"
        + String.join("\n", props.generatedGlobs())).substring(0, 12);
  }

  /** Rules plus configuration: equal versions give equal results for equal input (invariant 7). */
  public String version() {
    return version;
  }

  /** Extracts a version once per extractor version: one outcome per written part, none when already extracted. */
  List<Outcome> extract(long versionId) {
    if (jdbc.sql("SELECT COUNT(*) FROM extraction_result WHERE object_version_id = ? AND extractor_version = ?")
        .params(versionId, version).query(Long.class).single() > 0) {
      return List.of();
    }
    String payload = jdbc.sql("SELECT payload_json FROM source_object_version WHERE id = ?").param(versionId)
        .query(String.class).single();
    List<String> contributors = jdbc.sql("SELECT role || ':' || actor_key FROM contribution_link "
        + "WHERE object_version_id = ? ORDER BY id").param(versionId).query(String.class).list();
    ChangeSet cs = ChangeSet.of(JSON.readTree(payload), contributors);

    Set<String> seen = new HashSet<>();
    List<FileChange> kept = new ArrayList<>();
    ArrayNode filtered = JSON.createArrayNode();
    SortedSet<String> reasons = new TreeSet<>();
    for (FileChange f : cs.files()) {
      Reason r = filters.reason(f, seen);
      if (r == null) {
        kept.add(f);
      } else {
        filtered.addObject().put("path", f.path()).put("reason", r.name());
        reasons.add(r.name());
      }
    }
    List<List<FileChange>> parts = decompose(kept);
    List<List<Review>> reviews = reviews(cs.reviews(), parts);
    List<Outcome> outcomes = new ArrayList<>();
    for (int i = 0; i < parts.size(); i++) {
      ObjectNode facts = JSON.createObjectNode().put("mergeRequestIid", cs.mergeRequestIid());
      facts.set("commits", JSON.valueToTree(cs.commits()));
      facts.set("contributors", JSON.valueToTree(cs.contributors()));
      if (i == 0) {
        facts.set("filtered", filtered);
      }
      outcomes.add(part(versionId, i + 1, parts.size(), parts.get(i), reviews.get(i), facts,
          List.copyOf(reasons.isEmpty() ? Set.of("NO_CHANGES") : reasons)));
    }
    return outcomes;
  }

  private Outcome part(long versionId, int partNo, int partCount, List<FileChange> files, List<Review> reviews,
      ObjectNode facts, List<String> emptyReasons) {
    ArrayNode fileFacts = facts.putArray("files");
    SortedSet<String> technologies = new TreeSet<>();
    boolean semantic = !reviews.isEmpty();
    long chars = 0;
    StringBuilder input = new StringBuilder();
    for (FileChange f : files) {
      Category c = Detectors.category(f);
      SortedSet<String> tech = Detectors.technologies(f);
      semantic |= Detectors.SEMANTIC.contains(c);
      technologies.addAll(tech);
      chars += f.diff().length();
      input.append(f.path()).append('\u0000').append(f.diff()).append('\u0000');
      ObjectNode o = fileFacts.addObject().put("path", f.path()).put("category", c.name()).put("added", f.plus().size())
          .put("removed", f.minus().size()).put("hunks", f.hunks());
      if (f.renamed()) {
        o.put("oldPath", f.oldPath());
      }
      o.set("technologies", JSON.valueToTree(tech));
    }
    for (Review r : reviews) {
      chars += r.body().length();
      input.append(r.body()).append('\u0000');
    }
    facts.put("reviews", reviews.size());
    facts.set("technologies", JSON.valueToTree(technologies));
    String fingerprint = digest("SHA-256", input.toString());

    Decision decision;
    List<String> skip = List.of();
    Long duplicateOf = null;
    if (files.isEmpty() && reviews.isEmpty()) {
      decision = Decision.SKIP;
      skip = emptyReasons;
    } else {
      Optional<Long> original = jdbc.sql("SELECT id FROM extraction_result WHERE input_fingerprint = ? "
          + "AND extractor_version = ? AND decision <> 'SKIP' ORDER BY id FETCH FIRST 1 ROWS ONLY")
          .params(fingerprint, version).query(Long.class).optional();
      duplicateOf = original.orElse(null);
      decision = original.isPresent() ? Decision.SKIP : semantic ? Decision.AI_ELIGIBLE : Decision.DETERMINISTIC_ONLY;
      skip = original.isPresent() ? List.of(Reason.DUPLICATE.name()) : skip;
    }
    int tokens = decision == Decision.AI_ELIGIBLE ? (int) Math.ceilDiv(chars, CHARS_PER_TOKEN) : 0;
    jdbc.sql("INSERT INTO extraction_result (object_version_id, extractor_version, part_no, part_count, decision, "
        + "skip_reasons, est_prompt_tokens, input_fingerprint, duplicate_of_id, facts_json) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").params(versionId, version, partNo, partCount, decision.name(),
        skip.isEmpty() ? null : String.join(",", skip), tokens, fingerprint, duplicateOf, facts.toString()).update();
    return new Outcome(decision, skip, tokens);
  }

  /**
   * Splits kept files into parts of at most maxPartLines changed lines (a single larger file stays whole), keeping a
   * directory together when it fits. Within the cap this is one part. Always at least one (possibly empty) part.
   */
  List<List<FileChange>> decompose(List<FileChange> kept) {
    Map<String, List<FileChange>> byDir = new TreeMap<>();
    kept.forEach(f -> byDir.computeIfAbsent(f.dir(), d -> new ArrayList<>()).add(f));
    List<List<FileChange>> parts = new ArrayList<>();
    List<FileChange> current = new ArrayList<>();
    int lines = 0;
    for (List<FileChange> group : byDir.values()) {
      int size = group.stream().mapToInt(FileChange::lines).sum();
      if (lines + size > maxPartLines && !current.isEmpty()) {
        parts.add(current);
        current = new ArrayList<>();
        lines = 0;
      }
      for (FileChange f : group) {
        if (lines + f.lines() > maxPartLines && !current.isEmpty()) {
          parts.add(current);
          current = new ArrayList<>();
          lines = 0;
        }
        current.add(f);
        lines += f.lines();
      }
    }
    parts.add(current);
    return parts;
  }

  /** A diff-line note goes with the part holding its file; general notes and notes on dropped files with the first. */
  private static List<List<Review>> reviews(List<Review> reviews, List<List<FileChange>> parts) {
    Map<String, Integer> partOf = new HashMap<>();
    List<List<Review>> out = new ArrayList<>();
    for (int i = 0; i < parts.size(); i++) {
      out.add(new ArrayList<>());
      for (FileChange f : parts.get(i)) {
        partOf.put(f.path(), i);
      }
    }
    for (Review r : reviews) {
      out.get(partOf.getOrDefault(r.path(), 0)).add(r);
    }
    return out;
  }
}
