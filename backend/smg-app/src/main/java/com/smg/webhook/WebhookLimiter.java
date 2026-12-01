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
 * Fixed one-minute windows per client IP and per endpoint id, checked before the secret lookup so that a flood of bad
 * tokens is also cut off; the per-IP window caps a client that sprays endpoint ids (R2 #4). Its own budget, not the
 * login {@code ClientThrottle}: one GitLab instance legitimately sends many hooks. Only the first rejection of a window
 * is audited, and bad tokens likewise per (IP, endpoint). The size caps bound memory under random keys.
 */
@Component
class WebhookLimiter {
  private static final long WINDOW_MS = 60_000;

  private static final class Window {
    long start;
    int count;
  }

  private final Cache<String, Window> windows = Caffeine.newBuilder().maximumSize(10_000).build();
  private final Cache<String, Window> rejections = Caffeine.newBuilder().maximumSize(10_000).build();
  private final int perMinute;
  private final int perClientMinute;
  private final Clock clock;
  private final AuditService audit;

  WebhookLimiter(@Value("${smg.webhook.rate-limit-per-minute:600}") int perMinute,
      @Value("${smg.webhook.client-rate-limit-per-minute:3000}") int perClientMinute, Clock clock, AuditService audit) {
    this.perMinute = perMinute;
    this.perClientMinute = perClientMinute;
    this.clock = clock;
    this.audit = audit;
  }

  boolean allow(String client, long endpointId) {
    return allow("CLIENT", client, perClientMinute) && allow("ENDPOINT", String.valueOf(endpointId), perMinute);
  }

  private boolean allow(String type, String id, int perMinute) {
    Window w = windows.get(type + ":" + id, k -> new Window());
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
      audit.record(SECURITY, "WEBHOOK_RATE_LIMITED", DENIED, null, type, id, null);
    }
    return n <= perMinute;
  }

  /** A bad token: audits the first per (client, endpoint) and window; that row counts the ones suppressed before it. */
  void rejected(String client, long endpointId) {
    Window w = rejections.get(client + "|" + endpointId, k -> new Window());
    long now = clock.millis();
    int suppressed;
    synchronized (w) {
      if (now - w.start < WINDOW_MS) {
        w.count++;
        return;
      }
      suppressed = w.count;
      w.start = now;
      w.count = 0;
    }
    audit.record(SECURITY, "WEBHOOK_REJECTED", DENIED, null, "ENDPOINT", String.valueOf(endpointId),
        suppressed == 0 ? "invalid token" : "invalid token (" + suppressed + " more suppressed)");
  }
}
