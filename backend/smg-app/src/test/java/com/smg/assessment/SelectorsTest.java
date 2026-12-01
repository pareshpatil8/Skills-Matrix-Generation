package com.smg.assessment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** PR-F009 windows: 6/12/24 months, a custom range or all history, and their stable spec. */
class SelectorsTest {
  static final OffsetDateTime T = OffsetDateTime.parse("2026-01-01T00:00:00Z");

  static Selectors window(Integer months, OffsetDateTime from, OffsetDateTime to) {
    return new Selectors(null, null, null, null, null, months, from, to, false);
  }

  @Test
  void nullSetsBecomeEmptyAndSetsAreCopied() {
    Selectors s = window(null, null, null);
    assertThat(s.groups()).isEmpty();
    assertThat(s.projects()).isEmpty();
    assertThat(s.developers()).isEmpty();
    assertThat(s.excludeProjects()).isEmpty();
    assertThat(s.excludeDevelopers()).isEmpty();
    assertThat(new Selectors(null, null, null, null, null, null, null, null, null).scheduled()).isFalse();
    Selectors full = new Selectors(Set.of("g"), Set.of(1L), Set.of(2L), Set.of(3L), Set.of(4L), null, null, null, true);
    assertThat(full).extracting(Selectors::groups, Selectors::projects, Selectors::developers,
        Selectors::excludeProjects, Selectors::excludeDevelopers, Selectors::scheduled)
        .containsExactly(Set.of("g"), Set.of(1L), Set.of(2L), Set.of(3L), Set.of(4L), true);
  }

  @Test
  void windowsAndTheirSpecs() {
    for (int months : new int[] {6, 12, 24}) {
      assertThat(window(months, null, null).windowSpec()).isEqualTo("M" + months);
      assertThat(window(months, null, null).windowFrom(T)).isEqualTo(T.minusMonths(months));
    }
    assertThat(window(null, null, null).windowSpec()).isEqualTo("ALL");
    assertThat(window(null, null, null).windowFrom(T)).isNull();
    assertThat(window(null, T, null).windowSpec()).isEqualTo("C2026-01-01T00:00:00Z/open");
    assertThat(window(null, T, null).windowFrom(T.plusDays(9))).isEqualTo(T);
    // equal instants in other offsets give the same spec
    assertThat(window(null, T.withOffsetSameInstant(java.time.ZoneOffset.ofHours(2)),
        OffsetDateTime.parse("2026-02-01T02:00:00+02:00")).windowSpec())
        .isEqualTo("C2026-01-01T00:00:00Z/2026-02-01T00:00:00Z");
  }

  @Test
  void invalidWindowsAreRefused() {
    for (Runnable bad : new Runnable[] {() -> window(3, null, null), () -> window(0, null, null),
        () -> window(12, T, null), () -> window(null, null, T), () -> window(null, T, T),
        () -> window(null, T, T.minusSeconds(1))}) {
      assertThatThrownBy(bad::run).isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(window(null, T, T.plusNanos(1)).to()).isEqualTo(T.plusNanos(1));
  }
}
