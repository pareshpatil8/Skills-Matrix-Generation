package com.smg.ai;

import static com.smg.ai.FallbackFixtures.props;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ai.FallbackProperties.Authority;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FallbackPropertiesTest {
  @Test
  void defaultsAreTriageOnlyOneSlotAndNormalisedUrl() {
    FallbackProperties p = props("http://localhost:8081/");
    assertThat(p.baseUrl()).isEqualTo("http://localhost:8081");
    assertThat(p.authority()).isEqualTo(Authority.TRIAGE_ONLY);
    assertThat(p.maxConcurrency()).isEqualTo(1);
    assertThat(p.requestTimeout()).isEqualTo(Duration.ofMinutes(5));
    assertThat(p.deferFor()).isEqualTo(Duration.ofMinutes(1));
    assertThat(p.plaintext()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://localhost:1", "http://127.0.0.1:1", "http://127.1.2.3", "http://[::1]:1",
      "http://[0:0:0:0:0:0:0:1]", "http://127.0.0.199", "http://127.0.0.9", "http://127.250.0.1"})
  void plaintextIsAllowedOnLoopbackOnly(String url) {
    assertThat(props(url).plaintext()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"http://llm.example", "http://10.0.0.5:8080", "http://localhostx", "http://[::2]:1",
      "http://127.evil.example", "http://127.0.0.1.evil.example",
      "http://[::1%25zz]:1"})
  void plaintextToAnotherHostIsRefused(String url) {
    assertThatThrownBy(() -> props(url)).rootCause().isInstanceOf(IllegalStateException.class)
        .hasMessage(FallbackProperties.PLAINTEXT_REFUSED);
  }

  @Test
  void httpsOnAnotherHostIsFine() {
    assertThat(props("https://llm.example", "authority=SEMANTIC_QUALIFIED").authority())
        .isEqualTo(Authority.SEMANTIC_QUALIFIED);
    assertThat(props("https://llm.example").plaintext()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"base-url=ftp://localhost", "base-url=https:///v1", "base-url=localhost",
      "base-url=https://u:p@llm.example", "model=NULL", "model= ", "max-output-tokens=0", "max-concurrency=0",
      "connect-timeout=0s", "request-timeout=0s", "concurrency-wait=-1s", "defer-for=0s", "authority=ANYTHING", "context-window-tokens=269", "max-output-tokens=16384",
      "max-output-tokens=15565"})
  void invalidValuesFailStartup(String override) {
    assertThatThrownBy(() -> props("http://localhost:1", override)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void smallestValidValuesAreAccepted() {
    FallbackProperties p = props("http://localhost:1", "max-output-tokens=1", "max-concurrency=1", "defer-for=1s",
        "concurrency-wait=0s");
    assertThat(p.maxOutputTokens()).isEqualTo(1);
  }

  @Test
  void theContextWindowDefaultsAndLeavesRoomForInput() {
    FallbackProperties p = props("http://localhost:1");
    assertThat(p.contextWindowTokens()).isEqualTo(16_384);
    assertThat(p.inputBudget()).isEqualTo(16_384 - 256 - 820);
    // window 271: output 256, margin ceil(13.55) = 14, 1 input token left
    assertThat(props("http://localhost:1", "context-window-tokens=271").inputBudget()).isEqualTo(1);
    assertThat(props("http://localhost:1", "context-window-tokens=300").transport().contextWindowTokens())
        .isEqualTo(300);
  }

  @Test
  void transportReusesTheQwenClientSettingsWithASingleAttempt() {
    QwenProperties t = props("http://localhost:8081", "max-output-tokens=64").transport();
    assertThat(t.baseUrl()).isEqualTo("http://localhost:8081");
    assertThat(t.model()).isEqualTo("tiny-cpu-model");
    assertThat(t.maxOutputTokens()).isEqualTo(64);
    assertThat(t.retryMaxAttempts()).isEqualTo(1);
    assertThat(t.truststore()).isNull();
  }
}
