package com.smg.intelligence;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Intelligence parameters. {@code lowEciThreshold}: a scored result with ECI below it (or no ECI) is in the low-ECI
 * cohort and flagged "verify before high-impact assignment". The DRD fixes no value (§9 [O]); the default lives in
 * application.yml. A missing or out-of-range (0-100) value fails startup.
 */
@ConfigurationProperties("smg.intelligence")
record IntelligenceProperties(BigDecimal lowEciThreshold) {
  IntelligenceProperties {
    if (lowEciThreshold == null || lowEciThreshold.signum() < 0
        || lowEciThreshold.compareTo(BigDecimal.valueOf(100)) > 0) {
      throw new IllegalArgumentException("smg.intelligence.low-eci-threshold must be between 0 and 100");
    }
  }
}
