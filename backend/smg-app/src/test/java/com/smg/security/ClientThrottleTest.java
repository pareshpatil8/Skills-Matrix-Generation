package com.smg.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.audit.AuditService;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Token bucket arithmetic and the once-per-minute audit of a throttled client, on an injected clock. */
class ClientThrottleTest {
  static final long T0 = 1_900_000_000_000L;

  final Clock clock = mock(Clock.class);
  final AuditService audit = mock(AuditService.class);
  final ClientThrottle throttle = new ClientThrottle(3, clock, audit); // 3 per minute: one token every 20 s

  boolean at(long millis, String ip) {
    when(clock.millis()).thenReturn(T0 + millis);
    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/login");
    req.setRemoteAddr(ip);
    return throttle.allow(req);
  }

  void audited(int times, String ip) {
    verify(audit, times(times)).record(AuditService.Category.SECURITY, "RATE_LIMITED", AuditService.Outcome.DENIED, null,
        "CLIENT", ip, "POST /api/v1/auth/login");
  }

  @Test
  void burstThenOneTokenPerInterval() {
    assertThat(at(0, "a")).isTrue();
    assertThat(at(0, "a")).isTrue();
    assertThat(at(0, "a")).isTrue();
    assertThat(at(0, "a")).isFalse();
    assertThat(at(0, "b")).isTrue(); // per client
    assertThat(at(19_999, "a")).isFalse();
    assertThat(at(20_000, "a")).isTrue();
    assertThat(at(20_000, "a")).isFalse();
    assertThat(at(1_000_000, "a")).isTrue(); // idle: full again, not more
    assertThat(at(1_000_000, "a")).isTrue();
    assertThat(at(1_000_000, "a")).isTrue();
    assertThat(at(1_000_000, "a")).isFalse();
  }

  @Test
  void aThrottledClientIsAuditedOncePerMinute() {
    for (int i = 0; i < 3; i++) {
      at(0, "c");
    }
    audited(0, "c");
    assertThat(at(1, "c")).isFalse();
    assertThat(at(2, "c")).isFalse();
    audited(1, "c");
    for (int i = 0; i < 3; i++) {
      at(60_000, "c"); // the bucket refilled 3 tokens since t=0
    }
    assertThat(at(60_000, "c")).isFalse();
    audited(1, "c"); // still inside the audit minute started at t=1
    assertThat(at(60_001, "c")).isFalse();
    audited(2, "c");
  }
}
