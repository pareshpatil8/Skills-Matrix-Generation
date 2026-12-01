package com.smg.security;

import static com.smg.audit.AuditService.Category.SECURITY;
import static com.smg.audit.AuditService.Outcome.DENIED;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.smg.audit.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Per-client-IP budget for the unauthenticated paths that write audit rows: login and anonymous 403s (R1 Sev3 #4).
 * Token bucket in GCRA form: {@code smg.security.client-rate-limit} requests per minute, the same number as burst. A
 * throttled client gets at most one RATE_LIMITED audit row per minute. Buckets idle for a minute are full again, so
 * evicting them changes nothing; the size cap bounds memory under address spraying.
 */
@Component
class ClientThrottle {
  private static final long WINDOW_MS = 60_000;

  private static final class Bucket {
    long theoreticalArrival;
    long auditedUntil;
  }

  private final Cache<String, Bucket> buckets = Caffeine.newBuilder()
      .expireAfterAccess(Duration.ofMillis(WINDOW_MS)).maximumSize(100_000).build();
  private final long intervalMs;
  private final Clock clock;
  private final AuditService audit;

  ClientThrottle(@Value("${smg.security.client-rate-limit}") int perMinute, Clock clock, AuditService audit) {
    this.intervalMs = WINDOW_MS / perMinute;
    this.clock = clock;
    this.audit = audit;
  }

  /** True when the request may go on; otherwise the caller answers 429. */
  boolean allow(HttpServletRequest req) {
    String client = req.getRemoteAddr();
    Bucket b = buckets.get(client, k -> new Bucket());
    long now = clock.millis();
    boolean record;
    synchronized (b) {
      long tat = Math.max(b.theoreticalArrival, now);
      if (tat - now <= WINDOW_MS - intervalMs) {
        b.theoreticalArrival = tat + intervalMs;
        return true;
      }
      record = now >= b.auditedUntil;
      if (record) {
        b.auditedUntil = now + WINDOW_MS;
      }
    }
    if (record) {
      audit.record(SECURITY, "RATE_LIMITED", DENIED, null, "CLIENT", client, req.getMethod() + " " + req.getRequestURI());
    }
    return false;
  }
}
