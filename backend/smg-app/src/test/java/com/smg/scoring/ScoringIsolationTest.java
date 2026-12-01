package com.smg.scoring;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Invariant 17: scoring never calls Qwen, so no scoring class may reference anything in com.smg.ai. */
class ScoringIsolationTest {
  static final String AI = "com/smg/ai/";

  /** Classes in {@code pkg} whose constant pool names a com.smg.ai type. */
  static List<String> referencingAi(String pkg) throws Exception {
    Path root = Path.of(ScoringTask.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    try (Stream<Path> files = Files.walk(root.resolve(pkg))) {
      return files.filter(f -> f.toString().endsWith(".class"))
          .filter(f -> new String(read(f), ISO_8859_1).contains(AI)).map(f -> f.getFileName().toString()).toList();
    }
  }

  static byte[] read(Path f) {
    try {
      return Files.readAllBytes(f);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Test
  void noScoringClassDependsOnTheAiPackage() throws Exception {
    assertThat(referencingAi("com/smg/scoring")).isEmpty();
    assertThat(referencingAi("com/smg/ai")).isNotEmpty(); // the scan does see references
  }
}
