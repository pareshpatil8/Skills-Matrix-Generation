package com.smg.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ai.CircuitBreaker.State;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {
  final TestClock clock = new TestClock();
  final CircuitBreaker breaker = new CircuitBreaker(2, Duration.ofSeconds(30), clock);

  @Test
  void opensAtThresholdFailsFastThenHalfOpensAndCloses() {
    breaker.failure();
    breaker.check();
    assertThat(breaker.state()).isEqualTo(State.CLOSED);
    breaker.failure();
    assertThat(breaker.state()).isEqualTo(State.OPEN);
    assertThatThrownBy(breaker::check).isInstanceOf(PrimaryUnavailable.class).hasMessageContaining("open");
    clock.advance(Duration.ofSeconds(30).minusMillis(1));
    assertThatThrownBy(breaker::check).isInstanceOf(PrimaryUnavailable.class);
    clock.advance(Duration.ofMillis(1));
    breaker.check();
    assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
    breaker.success();
    assertThat(breaker.state()).isEqualTo(State.CLOSED);
    breaker.failure(); // counter was reset by the success
    assertThat(breaker.state()).isEqualTo(State.CLOSED);
  }

  @Test
  void halfOpenFailureReopensForAFullPeriod() {
    breaker.failure();
    breaker.failure();
    clock.advance(Duration.ofSeconds(30));
    breaker.check();
    clock.advance(Duration.ofSeconds(5));
    breaker.failure();
    assertThat(breaker.state()).isEqualTo(State.OPEN);
    clock.advance(Duration.ofSeconds(29));
    assertThatThrownBy(breaker::check).isInstanceOf(PrimaryUnavailable.class);
  }
}
