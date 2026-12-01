package com.smg.extract;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Extraction settings. An MR whose kept files change more than {@code maxPartLines} lines is decomposed into
 * sub-change-sets by directory; {@code generatedGlobs} mark generated or vendor paths. Both are part of the extractor
 * version, so changing them never reuses earlier results (invariant 7).
 */
@ConfigurationProperties("smg.extract")
public record ExtractionProperties(
    @DefaultValue("1500") int maxPartLines,
    @DefaultValue({"**/vendor/**", "**/node_modules/**", "**/third_party/**", "**/dist/**", "**/target/**",
        "**/generated/**", "**/generated-sources/**", "**/*.min.js", "**/*.min.css"}) List<String> generatedGlobs) {

  public ExtractionProperties {
    if (maxPartLines < 1 || generatedGlobs.stream().anyMatch(String::isBlank)) {
      throw new IllegalArgumentException("smg.extract: max-part-lines must be >= 1 and generated-globs non-blank");
    }
    generatedGlobs = List.copyOf(generatedGlobs);
  }
}
