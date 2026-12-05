package com.smg.scoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

/** PR-F058: Wilson 95% interval against published values. */
class WilsonTest {
  @Test
  void matchesKnownIntervals() {
    assertThat(Wilson.interval(5, 10)).containsExactly(new double[] {0.2366, 0.7634}, within(0.0001));
    assertThat(Wilson.interval(81, 100)).containsExactly(new double[] {0.7222, 0.8749}, within(0.0001));
    assertThat(Wilson.interval(0, 10)).containsExactly(new double[] {0, 0.2775}, within(0.0001));
    assertThat(Wilson.interval(10, 10)).containsExactly(new double[] {0.7225, 1}, within(0.0001));
  }
}
