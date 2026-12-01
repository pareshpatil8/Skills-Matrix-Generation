package com.smg.webhook;

import static com.smg.audit.AuditService.Category.SECURITY;
import static com.smg.audit.AuditService.Outcome.DENIED;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.smg.audit.AuditService;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fixed one-minute window per endpoint id, checked before authentication so that a flood of bad tokens is also cut off.
 * Only the first rejection of a window is audited. The size cap bounds memory under random endpoint ids.
 */
@Component
class WebhookLimiter {
  private static final long WINDOW_MS = 60_000;

  private static final class Window {
    long start;
    int count;
  }

  private final Cache<Long, Window> windows = Caffeine.newBuilder().maximumSize(10_000).build();
  private final int perMinute;
  private final Clock clock;
  private final AuditService audit;

  WebhookLimiter(@Value("${smg.webhook.rate-limit-per-minute:600}") int perMinute, Clock clock, AuditService audit) {
    this.perMinute = perMinute;
    this.clock = clock;
    this.audit = audit;
  }

  boolean allow(long endpointId) {
    Window w = windows.get(endpointId, k -> new Window());
    long now = clock.millis();
    int n;
    synchronized (w) {
      if (now - w.start >= WINDOW_MS) {
        w.start = now;
        w.count = 0;
      }
      n = ++w.count;
    }
    if (n == perMinute + 1) {
      audit.record(SECURITY, "WEBHOOK_RATE_LIMITED", DENIED, null, "ENDPOINT", String.valueOf(endpointId), null);
    }
    return n <= perMinute;
  }
}
