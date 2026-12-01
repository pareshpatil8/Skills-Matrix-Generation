package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class OrchestrationPropertiesTest {
  static final Duration S1 = Duration.ofSeconds(1);

  @Test
  void backoffDoublesUpToMax() {
    OrchestrationProperties p = new OrchestrationProperties(5, Duration.ofSeconds(10), Duration.ofSeconds(70), 20);
    assertThat(p.backoffAfter(1)).isEqualTo(Duration.ofSeconds(10));
    assertThat(p.backoffAfter(2)).isEqualTo(Duration.ofSeconds(20));
    assertThat(p.backoffAfter(3)).isEqualTo(Duration.ofSeconds(40));
    assertThat(p.backoffAfter(4)).isEqualTo(Duration.ofSeconds(70));
    assertThat(p.backoffAfter(Integer.MAX_VALUE)).isEqualTo(Duration.ofSeconds(70));
  }

  @Test
  void acceptsBoundaryValues() {
    assertThat(new OrchestrationProperties(1, S1, S1, 1).maxAttempts()).isEqualTo(1);
  }

  @Test
  void rejectsInvalidValues() {
    assertThatThrownBy(() -> new OrchestrationProperties(0, S1, S1, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new OrchestrationProperties(1, Duration.ZERO, S1, 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new OrchestrationProperties(1, S1, Duration.ofMillis(999), 1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new OrchestrationProperties(2, S1, S1, 1)).isInstanceOf(IllegalArgumentException.class);
  }
}
