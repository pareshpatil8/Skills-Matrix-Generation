package com.smg.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.smg.audit.AuditService;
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
  final WebhookLimiter limiter = new WebhookLimiter(2, clock, audit);

  @Test
  void windowAllowsLimitThenRejectsAndResetsExactlyAfterOneMinute() {
    assertThat(limiter.allow(1)).isTrue();
    assertThat(limiter.allow(1)).isTrue();
    assertThat(limiter.allow(1)).isFalse();
    clock.ms += 59_999;
    assertThat(limiter.allow(1)).isFalse();
    clock.ms += 1;
    assertThat(limiter.allow(1)).isTrue();
    assertThat(limiter.allow(1)).isTrue();
    assertThat(limiter.allow(1)).isFalse();
  }

  @Test
  void endpointsHaveSeparateBudgetsAndOnlyTheFirstRejectionOfAWindowIsAudited() {
    limiter.allow(1);
    limiter.allow(1);
    limiter.allow(1);
    limiter.allow(1);
    limiter.allow(1);
    assertThat(limiter.allow(2)).isTrue();
    verify(audit, times(1)).record(any(), eq("WEBHOOK_RATE_LIMITED"), any(), isNull(), eq("ENDPOINT"), eq("1"), isNull());
    clock.ms += 60_000;
    limiter.allow(1);
    limiter.allow(1);
    limiter.allow(1);
    verify(audit, times(2)).record(any(), eq("WEBHOOK_RATE_LIMITED"), any(), isNull(), eq("ENDPOINT"), eq("1"), isNull());
  }
}
