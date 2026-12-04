package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.scoring.LevelDescriptors.LevelDescriptor;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** PR-F057: complete descriptor sets and the deterministic score-to-descriptor mapping. */
class LevelDescriptorsTest {
  static List<LevelDescriptor> set(String technology) {
    return IntStream.rangeClosed(0, 10).mapToObj(l -> new LevelDescriptor(technology, l, technology + l, "i")).toList();
  }

  static List<LevelDescriptor> concat(List<LevelDescriptor> a, List<LevelDescriptor> b) {
    return Stream.concat(a.stream(), b.stream()).toList();
  }

  @Test
  void aCompleteGenericSetWithKnownTechnologySetsHasNoProblems() {
    assertThat(LevelDescriptors.problems(set("*"), Set.of())).isEmpty();
    assertThat(LevelDescriptors.problems(concat(set("*"), set("JAVA")), Set.of("JAVA"))).isEmpty();
  }

  @Test
  void incompleteDuplicatedUnknownOrMissingGenericSetsAreReported() {
    assertThat(LevelDescriptors.problems(set("JAVA"), Set.of("JAVA")))
        .containsExactly("Level descriptors need the generic set *");
    assertThat(LevelDescriptors.problems(concat(set("*"), set("KAFKA")), Set.of("JAVA")))
        .containsExactly("Unknown technology KAFKA");
    assertThat(LevelDescriptors.problems(set("*").subList(0, 10), Set.of()))
        .containsExactly("Level descriptors for * must cover levels 0-10 once each");
    List<LevelDescriptor> duplicate = concat(set("*"), List.of(new LevelDescriptor("*", 5, "again", "i")));
    assertThat(LevelDescriptors.problems(duplicate, Set.of()))
        .containsExactly("Level descriptors for * must cover levels 0-10 once each");
    assertThat(LevelDescriptors.problems(List.of(), Set.of())).containsExactly("Level descriptors need the generic set *");
  }

  @Test
  void aScoreMapsToItsFloorLevelInItsTechnologySetElseTheGenericSet() {
    List<LevelDescriptor> ds = concat(set("*"), set("JAVA"));
    assertThat(LevelDescriptors.applicable(ds, "JAVA", new BigDecimal("6.99")).orElseThrow().label()).isEqualTo("JAVA6");
    assertThat(LevelDescriptors.applicable(ds, "SQL", new BigDecimal("6.99")).orElseThrow().label()).isEqualTo("*6");
    assertThat(LevelDescriptors.applicable(ds, "SQL", new BigDecimal("7.00")).orElseThrow().label()).isEqualTo("*7");
    assertThat(LevelDescriptors.applicable(ds, "JAVA", null)).isEmpty();
    assertThat(LevelDescriptors.applicable(List.of(), "JAVA", BigDecimal.ONE)).isEmpty();
  }

  /** Acceptance: on the seeded methodology every score 0.00..10.00 maps to exactly one descriptor of its level. */
  @Test
  void everyScoreOfTheSeededMethodologyMapsToExactlyOneDescriptor() {
    try (ScoringDb db = new ScoringDb()) {
      long pilot = db.jdbc.sql("SELECT id FROM methodology_version WHERE name = 'Pilot methodology (EXPERIMENTAL)'")
          .query(Long.class).single();
      List<LevelDescriptor> ds = LevelDescriptors.load(db.jdbc, pilot);
      assertThat(LevelDescriptors.problems(ds, Set.of())).isEmpty();
      assertThat(ds.get(5)).isEqualTo(new LevelDescriptor("*", 5, "Independent practitioner",
          "Independently delivers normal work with meaningful tests and quality"));
      for (int cents = 0; cents <= 1000; cents++) {
        BigDecimal score = BigDecimal.valueOf(cents, 2);
        int expected = Math.min(cents / 100, 10);
        assertThat(ds.stream().filter(d -> d.level() == expected)).hasSize(1);
        assertThat(LevelDescriptors.applicable(ds, "ANGULAR", score).orElseThrow().level()).isEqualTo(expected);
      }
    }
  }
}
