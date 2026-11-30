package com.smg.orchestration;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Retry budget and exponential backoff (DRD §7.3 [C]). Recovery interval: smg.orchestration.recovery-interval. */
@ConfigurationProperties("smg.orchestration")
public record OrchestrationProperties(
    @DefaultValue("3") int maxAttempts,
    @DefaultValue("PT10S") Duration backoffInitial,
    @DefaultValue("PT10M") Duration backoffMax) {

  public OrchestrationProperties {
    if (maxAttempts < 1 || !backoffInitial.isPositive() || backoffMax.compareTo(backoffInitial) < 0) {
      throw new IllegalArgumentException("smg.orchestration: need max-attempts >= 1 and 0 < backoff-initial <= backoff-max");
    }
  }

  /** Delay before the next attempt after failed attempt n (1-based): initial * 2^(n-1), capped at max. */
  Duration backoffAfter(int attempt) {
    return Duration.ofMillis(Math.min(backoffMax.toMillis(), backoffInitial.toMillis() << Math.min(attempt - 1, 20)));
  }
}
