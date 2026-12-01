package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Comments never count; string literals are emptied on request. */
class CodeTest {
  @Test
  void lineAndBlockCommentsAreRemovedAndStringsAreKept() {
    assertThat(Code.uncommented("A.java", "a(); // commitSync(\nb(); /* @Test */ c();\n/* open"))
        .isEqualTo("a(); \nb();   c();\n ");
    assertThat(Code.uncommented("a.ts", "x // y")).isEqualTo("x ");
    assertThat(Code.uncommented("A.java", "s = \"http://x /* y */\"; t = 'a//b'; u = `c\n//d`;"))
        .isEqualTo("s = \"http://x /* y */\"; t = 'a//b'; u = `c\n//d`;");
  }

  @Test
  void theCloserIsSearchedAfterTheOpenerSoSlashStarSlashIsUnclosed() {
    assertThat(Code.uncommented("A.java", "/*/ commitSync();")).isEqualTo(" ");
  }

  @Test
  void stringsAreEmptiedWithTheirEscapesAndEndAtTheLineEndWhenUnclosed() {
    assertThat(Code.withoutStrings("f(\"a\\\"b\", 'c', `d\ne`) // \"x\"")).isEqualTo("f(\"\", '', ``) ");
    assertThat(Code.withoutStrings("g(\"open\nh();")).isEqualTo("g(\"\"\nh();");
    assertThat(Code.withoutStrings("\"unterminated")).isEqualTo("\"\"");
    assertThat(Code.withoutStrings("'a\\")).isEqualTo("''");
  }

  @Test
  void propertiesAndYamlCommentsAreRemoved() {
    String text = "# enable.auto.commit=false\n  ! enable.auto.commit=false\na=b # c\nkey: v\t#d\nx=y#z";
    assertThat(Code.uncommented("a.properties", text)).isEqualTo("\n\na=b\nkey: v\nx=y#z");
    assertThat(Code.uncommented("a.yml", "# c\nk: v")).isEqualTo("\nk: v");
    assertThat(Code.uncommented("a.yaml", "k: v #c")).isEqualTo("k: v");
  }
}
