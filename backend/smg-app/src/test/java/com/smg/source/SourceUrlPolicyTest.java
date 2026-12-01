package com.smg.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

class SourceUrlPolicyTest {
  final SourceUrlPolicy strict = strict();
  final SourceUrlPolicy plain = plain();

  // Fresh instances: PIT attributes constructor lambdas run in static initialisers to one arbitrary test only.
  static SourceUrlPolicy strict() {
    return new SourceUrlPolicy(false, new String[0], env("test"));
  }

  static SourceUrlPolicy plain() {
    return new SourceUrlPolicy(true, new String[] {""}, env("dev"));
  }

  static MockEnvironment env(String profile) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profile);
    return env;
  }

  static void rejected(SourceUrlPolicy p, String url, String message) {
    assertThatThrownBy(() -> p.check(url)).isInstanceOfSatisfying(ResponseStatusException.class,
        e -> assertThat(e.getStatusCode().value()).isEqualTo(400)).hasMessageContaining(message);
  }

  @Test
  void httpsIsCanonicalised() {
    assertThat(strict.check("  HTTPS://GitLab.Example.COM/  ")).isEqualTo("https://gitlab.example.com");
    assertThat(strict.check("https://h:8443/gitlab//")).isEqualTo("https://h:8443/gitlab");
    assertThat(strict.check("https://h/a/b")).isEqualTo("https://h/a/b");
  }

  @Test
  void httpIsRefusedUnlessTheFlagIsSet() {
    rejected(strict, "http://h", "must use https");
    assertThat(plain.check("http://h:9000/")).isEqualTo("http://h:9000");
    assertThat(plain.check("https://h")).isEqualTo("https://h");
    rejected(plain, "ftp://h", "https or http");
    rejected(strict, "ftp://h", "must use https");
  }

  @Test
  void malformedAndRiskyUrlsAreRefused() {
    rejected(strict, "ht tp://h", "not a valid URL");
    rejected(strict, "gitlab.example.com", "must use https");
    rejected(strict, "https:///x", "without credentials");
    rejected(strict, "https:opaque", "without credentials");
    rejected(strict, "https://user:pw@h", "without credentials");
    rejected(strict, "https://h?x=1", "without credentials");
    rejected(strict, "https://h#frag", "without credentials");
  }

  @Test
  void allowlistIsCaseInsensitiveTrimmedAndOptional() {
    SourceUrlPolicy p = new SourceUrlPolicy(false, new String[] {" GitLab.Example.com ", "", "sonar.example.com"}, env("prod"));
    assertThat(p.check("https://gitlab.EXAMPLE.com/x")).isEqualTo("https://gitlab.example.com/x");
    assertThat(p.check("https://sonar.example.com")).isEqualTo("https://sonar.example.com");
    rejected(p, "https://evil.example.com", "egress allowlist");
    assertThat(strict.check("https://anything.example")).isEqualTo("https://anything.example");
  }

  @Test
  void emptyAllowlistFailsStartupOutsideDevAndTest() {
    assertThatThrownBy(() -> new SourceUrlPolicy(false, new String[] {" "}, env("prod")))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("smg.sources.allowed-hosts");
    assertThatThrownBy(() -> new SourceUrlPolicy(false, new String[0], new MockEnvironment()))
        .isInstanceOf(IllegalStateException.class);
  }
}
