package com.smg.events;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** SSE tuning (DRD §11.2). The poll interval is smg.events.poll-interval (read by the scheduler directly). */
@ConfigurationProperties("smg.events")
public record EventProperties(
    @DefaultValue("PT15S") Duration heartbeat,
    @DefaultValue("PT30M") Duration timeout,
    @DefaultValue("5") int maxPerUser,
    @DefaultValue("100") int pageSize) {

  public EventProperties {
    if (!heartbeat.isPositive() || !timeout.isPositive() || maxPerUser < 1 || pageSize < 1) {
      throw new IllegalArgumentException("smg.events: heartbeat and timeout must be positive, max-per-user and page-size >= 1");
    }
  }
}
