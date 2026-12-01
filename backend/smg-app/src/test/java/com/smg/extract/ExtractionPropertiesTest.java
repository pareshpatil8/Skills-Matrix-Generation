package com.smg.extract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExtractionPropertiesTest {

  @Test
  void validatesAndCopies() {
    List<String> globs = new ArrayList<>(List.of("a/**"));
    ExtractionProperties p = new ExtractionProperties(1, globs);
    globs.add("b");
    assertThat(p.generatedGlobs()).containsExactly("a/**");
    assertThatThrownBy(() -> new ExtractionProperties(0, List.of())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new ExtractionProperties(5, List.of(" "))).isInstanceOf(IllegalArgumentException.class);
  }
}
