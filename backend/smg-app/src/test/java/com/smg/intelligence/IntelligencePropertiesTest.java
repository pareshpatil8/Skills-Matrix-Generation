package com.smg.intelligence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/** The low-ECI threshold is bound from configuration and checked (0-100, required) at startup. */
class IntelligencePropertiesTest {
  @Configuration
  @EnableConfigurationProperties(IntelligenceProperties.class)
  static class Config {}

  final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Config.class);

  @Test
  void boundsAreInclusiveAndAnythingElseIsRefused() {
    assertThat(new IntelligenceProperties(BigDecimal.ZERO).lowEciThreshold()).isZero();
    assertThat(new IntelligenceProperties(new BigDecimal("100")).lowEciThreshold()).isEqualByComparingTo("100");
    for (String bad : new String[] {"-0.01", "100.01"}) {
      assertThatThrownBy(() -> new IntelligenceProperties(new BigDecimal(bad)))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 0 and 100");
    }
    assertThatThrownBy(() -> new IntelligenceProperties(null)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void startupBindsAValidValueAndFailsFastOnABadOrMissingOne() {
    runner.withPropertyValues("smg.intelligence.low-eci-threshold=72.5").run(ctx -> assertThat(
        ctx.getBean(IntelligenceProperties.class).lowEciThreshold()).isEqualByComparingTo("72.5"));
    runner.withPropertyValues("smg.intelligence.low-eci-threshold=101").run(ctx -> assertThat(ctx).hasFailed()
        .getFailure().hasStackTraceContaining("smg.intelligence.low-eci-threshold must be between 0 and 100"));
    runner.run(ctx -> assertThat(ctx).hasFailed());
  }
}
