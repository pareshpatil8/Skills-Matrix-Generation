package com.smg.ingest.gitlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ingest.gitlab.GitLabVersion.Support;
import org.junit.jupiter.api.Test;

class GitLabVersionTest {
  static Support of(String v) {
    return GitLabVersion.support(v, 16, 19);
  }

  @Test
  void majorsAreClassifiedInclusively() {
    assertThat(of("15.11.13")).isEqualTo(Support.TOO_OLD);
    assertThat(of("16.0.0")).isEqualTo(Support.OK);
    assertThat(of("19.9.9-ee")).isEqualTo(Support.OK);
    assertThat(of("20.0.0")).isEqualTo(Support.ABOVE_TESTED);
    assertThat(of("100.2.1-pre")).isEqualTo(Support.ABOVE_TESTED);
  }

  @Test
  void textThatIsNotAVersionIsUnparseable() {
    for (String v : new String[] {"", "x16.1.0", "16", "16.x", "12345.1.0", "-16.1"}) {
      assertThat(of(v)).as(v).isEqualTo(Support.UNPARSEABLE);
    }
  }

  @Test
  void aRangeMustNotBeInverted() {
    GitLabVersion.check(16, 16);
    assertThatThrownBy(() -> GitLabVersion.check(17, 16)).isInstanceOf(IllegalArgumentException.class);
  }
}
