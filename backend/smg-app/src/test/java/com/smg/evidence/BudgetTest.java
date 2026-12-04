package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.evidence.Budget.Plan;
import com.smg.evidence.Budget.Unit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** T52: the conservative token estimate and the deterministic, line-boundary splitting. */
class BudgetTest {
  /** "file a\n" is 7 bytes; "1 xxxxx\n" is 8 bytes. */
  static Unit unit(String path, int line, String text) {
    return new Unit(path, line, text);
  }

  @ParameterizedTest
  @CsvSource({"'', 0", "a, 1", "abc, 1", "abcd, 2", "'{\"a\":1}', 3"})
  void asciiIsOneTokenPerThreeBytesRoundedUp(String text, int tokens) {
    assertThat(Budget.tokens(text)).isEqualTo(tokens);
  }

  @Test
  void multiByteTextIsNeverEstimatedBelowOneTokenPerCharacter() {
    String cjk = "日本語のコメント"; // 8 characters, 24 bytes: Qwen needs about one token per character
    assertThat(Budget.bytes(cjk)).isEqualTo(24);
    assertThat(Budget.tokens(cjk)).isEqualTo(8);
    assertThat(Budget.tokens("é".repeat(30))).isEqualTo(20); // 2 bytes per character
    assertThat(Budget.tokens("😀".repeat(3))).isEqualTo(4); // 4 bytes per character, 1 token each is far below
  }

  @Test
  void aSliceRendersAFileLineThenNumberedLinesAndReopensEachFile() {
    assertThat(Budget.render(List.of(unit("a", 1, "x"), unit("a", 3, "y"), unit("b", 2, "z"), unit("a", 4, "w"))))
        .isEqualTo("file a\n1 x\n3 y\nfile b\n2 z\nfile a\n4 w\n");
    assertThat(Budget.render(List.of())).isEmpty();
  }

  @Test
  void everythingFittingStaysOneRequestInOrder() {
    List<Unit> units = List.of(unit("a", 1, "xxxxx"), unit("a", 2, "xxxxx"), unit("b", 1, "xxxxx"));
    // 7 + 8 + 8 + 7 + 8 = 38 bytes
    Plan exact = Budget.split(units, 38);
    assertThat(exact.slices()).containsExactly(units);
    assertThat(exact.limitations()).isEmpty();
    assertThat(Budget.split(units, 37).slices()).containsExactly(units.subList(0, 2), units.subList(2, 3));
  }

  @Test
  void aLineThatDoesNotFitStartsTheNextRequestWhichRepeatsTheFileLine() {
    List<Unit> units = List.of(unit("a", 1, "xxxxx"), unit("a", 2, "xxxxx"), unit("a", 3, "xxxxx"));
    Plan plan = Budget.split(units, 22); // file line 7 + two lines of 8 = 23 > 22
    assertThat(plan.slices()).containsExactly(units.subList(0, 1), units.subList(1, 2), units.subList(2, 3));
    assertThat(Budget.split(units, 23).slices()).containsExactly(units.subList(0, 2), units.subList(2, 3));
    assertThat(plan.limitations()).isEmpty();
  }

  @Test
  void aSingleOversizedLineIsCutOnACharacterBoundaryAndReported() {
    Unit big = unit("a", 7, "日本語日本語"); // 18 bytes: "file a\n" 7 + "7 " 2 + text + newline 1
    Plan plan = Budget.split(List.of(unit("a", 1, "x"), big, unit("a", 9, "y")), 15); // room for 5 text bytes
    assertThat(plan.slices()).containsExactly(List.of(unit("a", 1, "x")), List.of(unit("a", 7, "日")),
        List.of(unit("a", 9, "y")));
    assertThat(plan.limitations()).containsExactly("TRUNCATED_LINE a:7");
  }

  @Test
  void aFirstLineThatIsTooLargeNeverLeavesAnEmptyRequestBehind() {
    Plan plan = Budget.split(List.of(unit("a", 1, "x".repeat(100))), 20);
    assertThat(plan.slices()).containsExactly(List.of(unit("a", 1, "x".repeat(10))));
    assertThat(plan.limitations()).containsExactly("TRUNCATED_LINE a:1");
  }

  @Test
  void noRoomMeansNothingIsSentAndItIsReported() {
    Plan plan = Budget.split(List.of(unit("a", 1, "x")), 0);
    assertThat(plan.slices()).isEmpty();
    assertThat(plan.limitations()).containsExactly("NO_ROOM_FOR_LINES");
    assertThat(Budget.split(List.of(unit("a", 1, "x")), -5).slices()).isEmpty();
  }

  @Test
  void aPartWithoutLinesIsOneEmptyRequest() {
    Plan plan = Budget.split(List.of(), 1);
    assertThat(plan.slices()).containsExactly(List.of());
    assertThat(plan.limitations()).isEmpty();
  }

  @Test
  void aSplitIsDeterministicAndLosesNoLine() {
    List<Unit> units = new java.util.ArrayList<>();
    for (int i = 1; i <= 40; i++) {
      units.add(unit(i <= 20 ? "a" : "b", i, "line number " + i));
    }
    Plan one = Budget.split(units, 90);
    assertThat(Budget.split(units, 90)).isEqualTo(one);
    assertThat(one.slices()).hasSizeGreaterThan(4).allSatisfy(s -> assertThat(Budget.bytes(Budget.render(s)))
        .isLessThanOrEqualTo(90));
    assertThat(one.slices().stream().flatMap(List::stream)).containsExactlyElementsOf(units);
  }

  @Test
  void halvesSplitOnALineBoundaryAndNeedTwoLines() {
    List<Unit> five = List.of(unit("a", 1, "a"), unit("a", 2, "b"), unit("a", 3, "c"), unit("a", 4, "d"),
        unit("a", 5, "e"));
    assertThat(Budget.halves(five)).containsExactly(five.subList(0, 2), five.subList(2, 5));
    assertThat(Budget.halves(five.subList(0, 2))).containsExactly(five.subList(0, 1), five.subList(1, 2));
    assertThat(Budget.halves(five.subList(0, 1))).isEmpty();
    assertThat(Budget.halves(List.of())).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"abc, 5, abc", "abc, 3, abc", "abc, 2, ab", "abc, 0, ''", "abc, -4, ''", "'', 3, ''", "é, 1, ''",
      "é, 2, é", "aé, 2, a", "日本, 5, 日", "日本, 6, 日本", "日本, 4, 日", "日本, 3, 日", "日本, 2, ''"})
  void cutNeverSplitsACharacter(String text, int max, String expected) {
    assertThat(Budget.cut(text, max)).isEqualTo(expected);
  }

  @Test
  void aFourByteCharacterIsKeptWholeOrDropped() {
    assertThat(Budget.cut("a😀", 4)).isEqualTo("a");
    assertThat(Budget.cut("a😀", 5)).isEqualTo("a😀");
  }
}
