package com.smg.extract;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.extract.ChangeSet.FileChange;
import com.smg.extract.Filters.Reason;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Each filter drops what carries no evidence, with its reason, and keeps everything else. */
class FiltersTest {
  final Filters filters = new Filters(List.of("**/vendor/**", "**/*.min.js"));

  static FileChange f(String path, String diff, boolean renamed) {
    return ChangeSet.of(ExtractDb.mr(List.of(ExtractDb.file(path, diff).put("renamed_file", renamed))), List.of())
        .files().get(0);
  }

  Reason reason(String path, String diff) {
    return filters.reason(f(path, diff, false), new HashSet<>());
  }

  @Test
  void binaryRenameAndEmpty() {
    assertThat(reason("a.png", "Binary files a/a.png and b/a.png differ")).isEqualTo(Reason.BINARY);
    assertThat(reason("a.png", "GIT binary patch\nliteral 5\nzcmZ")).isEqualTo(Reason.BINARY);
    assertThat(filters.reason(f("b.java", "", true), new HashSet<>())).isEqualTo(Reason.PURE_RENAME);
    assertThat(reason("b.java", "")).isEqualTo(Reason.NO_CONTENT);
    assertThat(filters.reason(f("b.java", "@@ -1 +1 @@\n-a();\n+b();", true), new HashSet<>())).isNull();
  }

  @Test
  void lockfilesAnywhereButNotManifests() {
    assertThat(reason("web/package-lock.json", "+x")).isEqualTo(Reason.LOCKFILE);
    assertThat(reason("yarn.lock", "+x")).isEqualTo(Reason.LOCKFILE);
    assertThat(reason("web/package.json", "+x")).isNull();
  }

  @Test
  void generatedByGlobOrMarker() {
    assertThat(reason("web/vendor/lib.js", "+x")).isEqualTo(Reason.GENERATED);
    assertThat(reason("vendor/lib.js", "+x")).isEqualTo(Reason.GENERATED);
    assertThat(reason("app.min.js", "+x")).isEqualTo(Reason.GENERATED);
    assertThat(reason("Gen.java", "+@Generated(\"jaxb\")")).isEqualTo(Reason.GENERATED);
    assertThat(reason("gen.ts", "+// DO NOT EDIT")).isEqualTo(Reason.GENERATED);
    assertThat(reason("E.java", "+@GeneratedValue")).isNull();
    assertThat(reason("vendors/lib.js", "+x")).isNull();
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', textBlock = """
      -int a=1;\\n+int a = 1;                                  | FORMATTING_ONLY
      -\\tfoo(a, b);\\n+foo(a,\\n+    b);                        | FORMATTING_ONLY
      -import b.B;\\n-import a.A;\\n+import a.A;\\n+import b.B;     | FORMATTING_ONLY
      +\\n+                                                     | FORMATTING_ONLY
      -a();\\n-b();\\n+b();\\n+a();                                | KEPT
      -import a.A;\\n+import a.B;                                | KEPT
      -x();\\n+import x;                                         | KEPT
      +int a = 1;                                               | KEPT
      """)
  void formattingOnlyIgnoresWhitespaceAndImportOrderButNotCodeOrder(String diff, String expected) {
    Reason r = reason("A.java", "@@ -1 +1 @@\n" + diff.replace("\\n", "\n").replace("\\t", "\t"));
    assertThat(r == null ? "KEPT" : r.name()).isEqualTo(expected);
  }

  @Test
  void sameContentTwiceIsDuplicateAndOnlyKeptFilesAreRemembered() {
    Set<String> seen = new HashSet<>();
    assertThat(filters.reason(f("yarn.lock", "@@ -1 +1 @@\n+x();", false), seen)).isEqualTo(Reason.LOCKFILE);
    assertThat(seen).isEmpty();
    assertThat(filters.reason(f("a/A.java", "@@ -1 +1 @@\n+x();", false), seen)).isNull();
    assertThat(filters.reason(f("b/B.java", "@@ -9 +9 @@\n+x();", false), seen)).isEqualTo(Reason.DUPLICATE);
    assertThat(filters.reason(f("c/C.java", "@@ -9 +9 @@\n-x();", false), seen)).isNull();
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', textBlock = """
      **/vendor/**  | vendor/a       | true
      **/vendor/**  | x/vendor/a/b   | true
      **/vendor/**  | vendors/a      | false
      dist/**       | dist/a/b.js    | true
      dist/**       | x/dist/a       | false
      *.min.js      | a.min.js       | true
      *.min.js      | x/a.min.js     | false
      *.min.js      | a-min.js       | false
      src/?.ts      | src/a.ts       | true
      src/?.ts      | src/ab.ts      | false
      src/?.ts      | src//.ts       | false
      **            | a/b/c          | true
      a.b           | axb            | false
      """)
  void globs(String glob, String path, boolean matches) {
    assertThat(Filters.glob(glob).matcher(path).matches()).isEqualTo(matches);
  }
}
