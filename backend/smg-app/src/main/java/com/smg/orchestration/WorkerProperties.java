package com.smg.orchestration;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Worker pool and adaptive throttling (PR-F013, PR-F044, N003). Workers stop claiming while process CPU load or heap
 * usage (both 0..1) is above its limit. {@code smg.worker.enabled=false} turns the pool off.
 */
@ConfigurationProperties("smg.worker")
public record WorkerProperties(
    @DefaultValue("2") int workers,
    @DefaultValue("PT2M") Duration leaseDuration,
    @DefaultValue("PT2S") Duration idlePoll,
    @DefaultValue("PT30S") Duration shutdownTimeout,
    @DefaultValue("0.85") double cpuMax,
    @DefaultValue("0.85") double heapMax) {

  public WorkerProperties {
    if (workers < 1 || !leaseDuration.isPositive() || !idlePoll.isPositive() || !shutdownTimeout.isPositive()) {
      throw new IllegalArgumentException("smg.worker: need workers >= 1 and positive lease-duration, idle-poll, shutdown-timeout");
    }
    if (!(cpuMax > 0 && cpuMax <= 1 && heapMax > 0 && heapMax <= 1)) {
      throw new IllegalArgumentException("smg.worker: cpu-max and heap-max must be in (0, 1]");
    }
  }
}
