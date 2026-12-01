package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** PR-F044: throttle engages over either limit, releases when both readings recover, limits are inclusive. */
class ThrottleTest {
  static final WorkerProperties PROPS = new WorkerProperties(1, Duration.ofSeconds(1), Duration.ofSeconds(1),
      Duration.ofSeconds(1), 0.8, 0.9);

  final AtomicReference<Throttle.Load> load = new AtomicReference<>(new Throttle.Load(0.1, 0.1));
  final Throttle throttle = new Throttle(PROPS, load::get);

  @Test
  void engagesOnEitherReadingAndReleasesOnRecovery() {
    assertThat(throttle.check().throttled()).isFalse();
    load.set(new Throttle.Load(0.81, 0.1));
    assertThat(throttle.check().throttled()).isTrue();
    load.set(new Throttle.Load(0.1, 0.91));
    assertThat(throttle.check().throttled()).isTrue();
    load.set(new Throttle.Load(0.95, 0.95));
    assertThat(throttle.check().throttled()).isTrue();
    load.set(new Throttle.Load(0.1, 0.1));
    assertThat(throttle.check().throttled()).isFalse();
  }

  @Test
  void limitsThemselvesAreNotOver() {
    load.set(new Throttle.Load(0.8, 0.9));
    assertThat(throttle.check().throttled()).isFalse();
  }

  @Test
  void stateReportsReadingsAndLimits() {
    load.set(new Throttle.Load(0.3, 0.4));
    assertThat(throttle.check()).isEqualTo(new Throttle.State(false, 0.3, 0.4, 0.8, 0.9));
  }

  @Test
  void realProbeReadsTheJvm() {
    Throttle.Load sample = Throttle.sample();
    assertThat(sample.cpu()).isBetween(0.0, 1.0);
    assertThat(sample.heap()).isGreaterThan(0.0).isLessThanOrEqualTo(1.0);
    assertThat(new Throttle(PROPS).check().heap()).isGreaterThan(0.0);
  }
}
