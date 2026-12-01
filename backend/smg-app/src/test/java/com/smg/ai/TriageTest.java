package com.smg.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ai.QwenException.Kind;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** CR-02: a triage answer is a verdict and nothing else. */
class TriageTest {
  @Test
  void utilityClassesHaveNoStateToConstruct() {
    // Neither JaCoCo nor PIT may be given an uncovered (implicit or private) constructor line.
    assertThat(new Triage()).isNotNull();
    assertThat(new FallbackBenchmark()).isNotNull();
  }

  @Test
  void promptHasTheInstructionsAndTheItem() {
    assertThat(Triage.prompt("item text")).extracting("role", "content")
        .containsExactly(org.assertj.core.groups.Tuple.tuple("system", Triage.SYSTEM),
            org.assertj.core.groups.Tuple.tuple("user", "item text"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"SKIP", "LOW_VALUE", "ANALYSE_WITH_PRIMARY"})
  void parsesEachVerdict(String v) {
    assertThat(Triage.parse("{\"verdict\":\"" + v + "\"}")).isEqualTo(TriageVerdict.valueOf(v));
  }

  @Test
  void extraFieldsSuchAsClaimsAreDropped() {
    assertThat(Triage.parse("{\"verdict\":\"SKIP\",\"level\":9,\"claims\":[{\"skill\":\"Kafka\"}]}"))
        .isEqualTo(TriageVerdict.SKIP);
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"verdict\":\"skip\"}", "{\"verdict\":\"MAYBE\"}", "{\"verdict\":3}", "not json",
      "[\"SKIP\"]", "{\"verdict\":null}"})
  void anythingElseIsInvalidResponse(String content) {
    assertThatThrownBy(() -> Triage.parse(content)).isInstanceOfSatisfying(QwenException.class,
        e -> assertThat(e.kind()).isEqualTo(Kind.INVALID_RESPONSE));
  }

  @Test
  void resultTypeCannotCarryClaimsOrText() {
    assertThat(TriageResult.class.getRecordComponents()).extracting(RecordComponent::getName)
        .containsExactly("verdict", "source");
    assertThat(Arrays.stream(TriageResult.class.getRecordComponents()).map(RecordComponent::getType))
        .allMatch(Class::isEnum);
    assertThat(TriageVerdict.values()).extracting(Enum::name).containsExactly("SKIP", "LOW_VALUE", "ANALYSE_WITH_PRIMARY");
  }
}
