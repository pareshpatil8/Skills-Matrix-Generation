package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** CR-03: each typed validator confirms its claim in the diff text and rejects the near miss. */
class ClaimValidatorsTest {
  static boolean check(String type, String path, String span, String text) {
    return ClaimValidators.REGISTRY.get(type).supports(path, span, text);
  }

  @Test
  void kafkaManualCommitNeedsACommitCallAndAutoCommitOff() {
    String call = "+  consumer.commitSync();";
    assertThat(check("KAFKA_MANUAL_COMMIT", "A.java", call, "+enable.auto.commit=false")).isTrue();
    assertThat(check("KAFKA_MANUAL_COMMIT", "A.java", "+  consumer.commitAsync (cb);",
        "props.put(ENABLE_AUTO_COMMIT_CONFIG, \"false\")")).isTrue();
    assertThat(check("KAFKA_MANUAL_COMMIT", "A.java", call, "+enable.auto.commit=true")).isFalse();
    assertThat(check("KAFKA_MANUAL_COMMIT", "A.java", "+  consumer.poll();", "+enable-auto-commit: false")).isFalse();
  }

  @Test
  void unitTestNeedsATestPathAndATestCase() {
    assertThat(check("UNIT_TEST_ADDED", "src/test/java/ATest.java", "+@Test\n+void a() {}", "")).isTrue();
    assertThat(check("UNIT_TEST_ADDED", "app/a.spec.ts", "+  it('works', () => {", "")).isTrue();
    assertThat(check("UNIT_TEST_ADDED", "src/main/java/A.java", "+@Test", "")).isFalse();
    assertThat(check("UNIT_TEST_ADDED", "src/test/java/ATest.java", "+void helper() {}", "")).isFalse();
  }

  @Test
  void parameterizedSqlNeedsAPlaceholderAndNoConcatenation() {
    assertThat(check("PARAMETERIZED_SQL", "A.java", "\"SELECT * FROM t WHERE id = ?\"", "")).isTrue();
    assertThat(check("PARAMETERIZED_SQL", "A.java", "\"UPDATE t SET a = :a\"", "")).isTrue();
    assertThat(check("PARAMETERIZED_SQL", "A.java", "\"SELECT * FROM t WHERE a = ? AND b = \" + b", "")).isFalse();
    assertThat(check("PARAMETERIZED_SQL", "A.java", "\"SELECT 1 FROM dual\"", "")).isFalse();
  }

  @Test
  void sqlConcatenationNeedsAVariableAppendedToSql() {
    assertThat(check("SQL_STRING_CONCATENATION", "A.java", "\"SELECT * FROM t WHERE id = \" + id", "")).isTrue();
    assertThat(check("SQL_STRING_CONCATENATION", "A.java", "\"SELECT * FROM t WHERE id = ?\" + \"\"", "")).isFalse();
  }

  @Test
  void aCallInsideAStringDoesNotCount() {
    assertThat(check("KAFKA_MANUAL_COMMIT", "A.java", "log(\"consumer.commitSync(\");", "enable.auto.commit=false"))
        .isFalse();
    assertThat(check("UNIT_TEST_ADDED", "src/test/java/ATest.java", "x(\"@Test it(\");", "")).isFalse();
  }

  @Test
  void opposites() {
    assertThat(ClaimValidators.OPPOSITE).containsEntry("PARAMETERIZED_SQL", "SQL_STRING_CONCATENATION")
        .containsEntry("SQL_STRING_CONCATENATION", "PARAMETERIZED_SQL").hasSize(2);
  }
}
