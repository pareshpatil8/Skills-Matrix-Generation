package com.smg.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.smg.audit.AuditService;
import com.smg.audit.AuditService.Category;
import com.smg.audit.AuditService.Outcome;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class WebhookLimiterTest {
  static final class Now extends Clock {
    long ms = 1_000_000;

    @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }

    @Override public Clock withZone(java.time.ZoneId zone) { return this; }

    @Override public Instant instant() { return Instant.ofEpochMilli(ms); }
  }

  final Now clock = new Now();
  final AuditService audit = mock(AuditService.class);
  final WebhookLimiter limiter = new WebhookLimiter(2, 3, clock, audit);

  @Test
  void windowAllowsLimitThenRejectsAndResetsExactlyAfterOneMinute() {
    assertThat(limiter.allow("a", 1)).isTrue();
    assertThat(limiter.allow("b", 1)).isTrue();
    assertThat(limiter.allow("c", 1)).isFalse();
    clock.ms += 59_999;
    assertThat(limiter.allow("d", 1)).isFalse();
    clock.ms += 1;
    assertThat(limiter.allow("e", 1)).isTrue();
    assertThat(limiter.allow("f", 1)).isTrue();
    assertThat(limiter.allow("g", 1)).isFalse();
  }

  @Test
  void endpointsHaveSeparateBudgetsAndOnlyTheFirstRejectionOfAWindowIsAudited() {
    for (int i = 0; i < 5; i++) {
      limiter.allow("ip" + i, 1);
    }
    assertThat(limiter.allow("x", 2)).isTrue();
    verify(audit, times(1)).record(any(), eq("WEBHOOK_RATE_LIMITED"), any(), isNull(), eq("ENDPOINT"), eq("1"), isNull());
    clock.ms += 60_000;
    limiter.allow("y", 1);
    limiter.allow("y", 1);
    limiter.allow("z", 1);
    verify(audit, times(2)).record(any(), eq("WEBHOOK_RATE_LIMITED"), any(), isNull(), eq("ENDPOINT"), eq("1"), isNull());
  }

  @Test
  void oneClientIsCappedAcrossEndpointIds() {
    assertThat(limiter.allow("spray", 10)).isTrue();
    assertThat(limiter.allow("spray", 11)).isTrue();
    assertThat(limiter.allow("spray", 12)).isTrue();
    assertThat(limiter.allow("spray", 13)).isFalse(); // the fourth endpoint id still has budget, the client has none
    assertThat(limiter.allow("spray", 14)).isFalse();
    assertThat(limiter.allow("other", 13)).isTrue();
    verify(audit, times(1)).record(Category.SECURITY, "WEBHOOK_RATE_LIMITED", Outcome.DENIED, null, "CLIENT", "spray",
        null);
  }

  @Test
  void badTokensAreAuditedOncePerClientEndpointAndWindowWithTheSuppressedCount() {
    limiter.rejected("ip", 1);
    limiter.rejected("ip", 1);
    limiter.rejected("ip", 1);
    limiter.rejected("ip", 2);
    limiter.rejected("ip2", 1);
    verify(audit, times(2)).record(Category.SECURITY, "WEBHOOK_REJECTED", Outcome.DENIED, null, "ENDPOINT", "1",
        "invalid token");
    verify(audit, times(3)).record(any(), any(), any(), any(), any(), any(), eq("invalid token"));
    clock.ms += 59_999;
    limiter.rejected("ip", 1);
    verifyNoMoreInteractions(audit);
    clock.ms += 1;
    limiter.rejected("ip", 1);
    verify(audit).record(Category.SECURITY, "WEBHOOK_REJECTED", Outcome.DENIED, null, "ENDPOINT", "1",
        "invalid token (3 more suppressed)");
    clock.ms += 60_000;
    limiter.rejected("ip", 1);
    verify(audit, times(4)).record(any(), any(), any(), any(), any(), any(), eq("invalid token"));
  }
}
