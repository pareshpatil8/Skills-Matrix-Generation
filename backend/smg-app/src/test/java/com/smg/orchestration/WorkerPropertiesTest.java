package com.smg.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class WorkerPropertiesTest {
  static final Duration S1 = Duration.ofSeconds(1);

  static WorkerProperties of(int workers, Duration lease, Duration idle, Duration shutdown, double cpu, double heap) {
    return new WorkerProperties(workers, lease, idle, shutdown, cpu, heap);
  }

  @Test
  void defaultsAreTwoWorkersAndEightyFivePercent() {
    WorkerProperties p = new Binder(new MapConfigurationPropertySource(Map.of())).bindOrCreate("smg.worker",
        WorkerProperties.class);
    assertThat(p).isEqualTo(of(2, Duration.ofMinutes(2), Duration.ofSeconds(2), Duration.ofSeconds(30), 0.85, 0.85));
  }

  @Test
  void acceptsBoundaryValues() {
    assertThat(of(1, S1, S1, S1, 1, 1).workers()).isEqualTo(1);
    assertThat(of(1, S1, S1, S1, Double.MIN_VALUE, Double.MIN_VALUE).cpuMax()).isPositive();
  }

  @Test
  void rejectsInvalidValues() {
    assertThatThrownBy(() -> of(0, S1, S1, S1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, Duration.ZERO, S1, S1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, S1, Duration.ZERO, S1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, S1, S1, Duration.ZERO, 1, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, S1, S1, S1, 0, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, S1, S1, S1, 1.01, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, S1, S1, S1, 1, 0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, S1, S1, S1, 1, 1.01)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> of(1, S1, S1, S1, Double.NaN, 1)).isInstanceOf(IllegalArgumentException.class);
  }
}
