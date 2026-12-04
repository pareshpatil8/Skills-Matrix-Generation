package com.smg.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** Guards the deployment-critical settings of application-prod.yml (DEC-011, D-06, PR-F045). */
class ProdProfileConfigTest {
  private final PropertySource<?> prod = load();

  private static PropertySource<?> load() {
    try {
      return new YamlPropertySourceLoader().load("prod", new ClassPathResource("application-prod.yml")).get(0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void deploymentSettings() {
    assertThat(prod.getProperty("server.forward-headers-strategy")).isEqualTo("${SERVER_FORWARD_HEADERS_STRATEGY:none}");
    assertThat(prod.getProperty("smg.ai.qwen.allow-plaintext-http")).isEqualTo(false);
    assertThat(prod.getProperty("smg.ai.qwen.base-url")).isEqualTo("${SMG_QWEN_BASE_URL}");
    assertThat(prod.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
    assertThat(prod.getProperty("management.endpoint.health.probes.enabled")).isEqualTo(true);
    assertThat(prod.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
    assertThat(prod.getProperty("logging.structured.format.console")).isEqualTo("ecs");
  }
}
