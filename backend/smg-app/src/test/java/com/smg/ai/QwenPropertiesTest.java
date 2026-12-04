package com.smg.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

public class QwenPropertiesTest {
  /** Binds smg.ai.qwen.* like Spring does: https base URL and model preset; "key=value" overrides, "key=" + NULL removes. */
  public static QwenProperties bind(String... overrides) {
    Map<String, String> m = new HashMap<>(Map.of("base-url", "https://qwen.example:8443/", "model", "qwen-placeholder-model"));
    for (String o : overrides) {
      String[] kv = o.split("=", 2);
      if (kv[1].equals("NULL")) {
        m.remove(kv[0]);
      } else {
        m.put(kv[0], kv[1]);
      }
    }
    Map<String, String> full = new HashMap<>();
    m.forEach((k, v) -> full.put("smg.ai.qwen." + k, v));
    return new Binder(new MapConfigurationPropertySource(full)).bind("smg.ai.qwen", QwenProperties.class).get();
  }

  @Test
  void defaultsAndNormalisedBaseUrl() {
    QwenProperties p = bind();
    assertThat(p.baseUrl()).isEqualTo("https://qwen.example:8443");
    assertThat(p.plaintext()).isFalse();
    assertThat(p.retryMaxAttempts()).isEqualTo(3);
    assertThat(p.slotLease()).isEqualTo(Duration.ofMinutes(1));
    assertThat(p.truststore()).isNull();
    assertThat(p.keystore()).isNull();
    assertThat(p.contextWindowTokens()).isEqualTo(235_000);
    assertThat(p.contextSafetyMargin()).isEqualTo(0.05);
    assertThat(p.inputBudget()).isEqualTo(235_000 - 2048 - 11_750);
    assertThat(p.maxConnections()).isEqualTo(2);
    assertThat(p.transportCooldown()).isEqualTo(p.requestTimeout()).isEqualTo(Duration.ofMinutes(2));
    assertThat(p.deferBackoffMax()).isEqualTo(Duration.ofMinutes(10));
    assertThat(bind("slot-cooldown-after-transport-error=5s").transportCooldown()).isEqualTo(Duration.ofSeconds(5));
  }

  @Test
  void theInputBudgetIsWindowMinusOutputMinusRoundedUpMargin() {
    QwenProperties p = bind("context-window-tokens=1000", "max-output-tokens=100", "context-safety-margin=0.0555");
    assertThat(p.inputBudget()).isEqualTo(1000 - 100 - 56);
    assertThat(bind("context-window-tokens=101", "max-output-tokens=100", "context-safety-margin=0").inputBudget())
        .isOne();
  }

  @Test
  void plaintextHttpNeedsTheFlag() {
    assertThatThrownBy(() -> bind("base-url=http://qwen.example")).rootCause()
        .isInstanceOf(IllegalStateException.class).hasMessage(QwenProperties.PLAINTEXT_REFUSED);
    assertThat(bind("base-url=http://qwen.example", "allow-plaintext-http=true").plaintext()).isTrue();
  }

  @Test
  void smallestValidValuesAreAccepted() {
    QwenProperties p = bind("max-output-tokens=1", "retry-max-attempts=1", "breaker-failure-threshold=1",
        "retry-backoff-initial=1s", "retry-backoff-max=1s", "slot-lease=1s", "slot-wait=0s", "max-connections=1",
        "slot-cooldown-after-transport-error=0s", "defer-backoff-max=1ms", "context-safety-margin=0",
        "context-window-tokens=2");
    assertThat(p.slotWait()).isZero();
    assertThat(p.transportCooldown()).isZero();
    assertThat(bind("context-window-tokens=2157").inputBudget()).isOne();
  }

  @ParameterizedTest
  @ValueSource(strings = {"base-url=ftp://qwen.example", "base-url=https:///v1", "base-url=qwen.example",
      "base-url=https://user:pw@qwen.example", "model=NULL", "model= ", "max-output-tokens=0", "retry-max-attempts=0",
      "breaker-failure-threshold=0", "connect-timeout=0s", "request-timeout=0s", "retry-backoff-initial=0s",
      "retry-backoff-max=999ms", "breaker-open-duration=0s", "slot-lease=999ms", "slot-wait=-1s",
      "max-connections=0", "slot-cooldown-after-transport-error=-1s", "defer-backoff-max=0s",
      "context-safety-margin=-0.01", "context-safety-margin=NaN", "context-safety-margin=1",
      "context-window-tokens=2048", "context-window-tokens=2049", "context-window-tokens=2156"})
  void invalidSettingsFailStartup(String override) {
    assertThatThrownBy(() -> bind(override)).rootCause().isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("smg.ai.qwen");
  }

  @Test
  void storeNeedsPathAndPasswordAndHidesThePassword() {
    assertThatThrownBy(() -> bind("truststore.path=/x.p12")).rootCause().hasMessageContaining("path and password");
    assertThatThrownBy(() -> bind("truststore.password=pw")).rootCause().hasMessageContaining("path and password");
    QwenProperties.Store s = bind("truststore.path=/x.p12", "truststore.password=s3cret").truststore();
    assertThat(s.type()).isEqualTo("PKCS12");
    assertThat(s.toString()).isEqualTo("Store[path=" + Path.of("/x.p12") + ", type=PKCS12]");
  }
}
