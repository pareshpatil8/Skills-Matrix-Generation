package com.smg.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class SourceUrlPolicyTest {
  static final SourceUrlPolicy STRICT = new SourceUrlPolicy(false, new String[0]);
  static final SourceUrlPolicy PLAIN = new SourceUrlPolicy(true, new String[] {""});

  static void rejected(SourceUrlPolicy p, String url, String message) {
    assertThatThrownBy(() -> p.check(url)).isInstanceOfSatisfying(ResponseStatusException.class,
        e -> assertThat(e.getStatusCode().value()).isEqualTo(400)).hasMessageContaining(message);
  }

  @Test
  void httpsIsCanonicalised() {
    assertThat(STRICT.check("  HTTPS://GitLab.Example.COM/  ")).isEqualTo("https://gitlab.example.com");
    assertThat(STRICT.check("https://h:8443/gitlab//")).isEqualTo("https://h:8443/gitlab");
    assertThat(STRICT.check("https://h/a/b")).isEqualTo("https://h/a/b");
  }

  @Test
  void httpIsRefusedUnlessTheFlagIsSet() {
    rejected(STRICT, "http://h", "must use https");
    assertThat(PLAIN.check("http://h:9000/")).isEqualTo("http://h:9000");
    assertThat(PLAIN.check("https://h")).isEqualTo("https://h");
    rejected(PLAIN, "ftp://h", "https or http");
    rejected(STRICT, "ftp://h", "must use https");
  }

  @Test
  void malformedAndRiskyUrlsAreRefused() {
    rejected(STRICT, "ht tp://h", "not a valid URL");
    rejected(STRICT, "gitlab.example.com", "must use https");
    rejected(STRICT, "https:///x", "without credentials");
    rejected(STRICT, "https:opaque", "without credentials");
    rejected(STRICT, "https://user:pw@h", "without credentials");
    rejected(STRICT, "https://h?x=1", "without credentials");
    rejected(STRICT, "https://h#frag", "without credentials");
  }

  @Test
  void allowlistIsCaseInsensitiveTrimmedAndOptional() {
    SourceUrlPolicy p = new SourceUrlPolicy(false, new String[] {" GitLab.Example.com ", "", "sonar.example.com"});
    assertThat(p.check("https://gitlab.EXAMPLE.com/x")).isEqualTo("https://gitlab.example.com/x");
    assertThat(p.check("https://sonar.example.com")).isEqualTo("https://sonar.example.com");
    rejected(p, "https://evil.example.com", "egress allowlist");
    assertThat(STRICT.check("https://anything.example")).isEqualTo("https://anything.example");
  }
}
