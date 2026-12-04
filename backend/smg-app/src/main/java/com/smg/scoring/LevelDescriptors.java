package com.smg.scoring;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * PR-F057: a methodology version's 0..10 proficiency level descriptors (PRD §17.1). Technology "*" is the generic
 * set; a taxonomy technology code overrides it with technology-specific anchors.
 */
interface LevelDescriptors {
  String GENERIC = "*";
  List<Integer> LEVELS = IntStream.rangeClosed(0, 10).boxed().toList();

  record LevelDescriptor(@NotBlank @Size(max = 64) String technology, @Min(0) @Max(10) int level,
      @NotBlank @Size(max = 100) String label, @NotBlank @Size(max = 1000) String interpretation) {
  }

  static List<LevelDescriptor> load(JdbcClient jdbc, long methodologyId) {
    return jdbc.sql("SELECT technology_code AS technology, score_level AS level, label, interpretation "
        + "FROM level_descriptor WHERE methodology_version_id = ? ORDER BY technology_code, score_level")
        .param(methodologyId).query(LevelDescriptor.class).list();
  }

  /** Why {@code ds} is not a complete set: "*" required, each set covers 0..10 once, technologies must be known. */
  static List<String> problems(List<LevelDescriptor> ds, Set<String> technologies) {
    Map<String, List<Integer>> sets = ds.stream()
        .collect(groupingBy(LevelDescriptor::technology, TreeMap::new, mapping(LevelDescriptor::level, toList())));
    List<String> problems = new ArrayList<>();
    if (!sets.containsKey(GENERIC)) {
      problems.add("Level descriptors need the generic set *");
    }
    sets.forEach((t, levels) -> {
      if (!t.equals(GENERIC) && !technologies.contains(t)) {
        problems.add("Unknown technology " + t);
      }
      if (!levels.stream().sorted().toList().equals(LEVELS)) {
        problems.add("Level descriptors for " + t + " must cover levels 0-10 once each");
      }
    });
    return problems;
  }

  /**
   * The one descriptor for {@code score}: level FLOOR(score) in the technology's own set if it has one, else in "*".
   * Empty for a null (non-numeric) score.
   */
  static Optional<LevelDescriptor> applicable(List<LevelDescriptor> ds, String technology, BigDecimal score) {
    if (score == null) {
      return Optional.empty();
    }
    int level = score.setScale(0, RoundingMode.FLOOR).intValue();
    String set = ds.stream().anyMatch(d -> d.technology().equals(technology)) ? technology : GENERIC;
    return ds.stream().filter(d -> d.technology().equals(set) && d.level() == level).findFirst();
  }
}
