package com.smg.extract;

import static com.smg.extract.ExtractDb.JSON;
import static com.smg.extract.ExtractDb.file;
import static com.smg.extract.ExtractDb.mr;
import static com.smg.extract.ExtractDb.note;
import static org.assertj.core.api.Assertions.assertThat;

import com.smg.extract.ChangeSet.FileChange;
import com.smg.extract.Extractor.Decision;
import com.smg.extract.Extractor.Outcome;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Change sets, filters, decomposition, eligibility, duplicates and immutability per extractor version. */
class ExtractorTest {
  static final String SVC = "@@ -1 +1,2 @@\n-x\n+@Service\n+class Svc {}";
  static final String MOVE = "@@ -1 +1 @@\n-a();\n+b();";

  final ExtractDb db = new ExtractDb();
  final Extractor extractor = new Extractor(db.jdbc, new ExtractionProperties(1500, List.of("**/vendor/**")));

  @AfterEach
  void close() {
    db.close();
  }

  static int tokens(String... texts) {
    int chars = 0;
    for (String t : texts) {
      chars += t.length();
    }
    return (chars + 3) / 4;
  }


  List<String> run(long version) {
    extractor.extract(version);
    return db.rows(version);
  }

  @Test
  void smallMrIsOneAiEligiblePartWithNeutralFactsAndFilterReasons() {
    long v = db.mr(mr(List.of(file("src/main/java/a/Svc.java", SVC), file("web/package-lock.json", "+x"),
        file("web/vendor/v.js", "+y"), file("src/main/java/a/New.java", MOVE).put("old_path", "Old.java")
            .put("renamed_file", true))));
    db.link(v, "AUTHOR", "EMAIL:a@x");
    assertThat(extractor.extract(v)).containsExactly(new Outcome(Decision.AI_ELIGIBLE, List.of(), tokens(SVC, MOVE)));
    assertThat(db.rows(v)).containsExactly("1/1 AI_ELIGIBLE - " + tokens(SVC, MOVE) + " -");
    assertThat(db.facts(v)).containsExactly("{\"mergeRequestIid\":7,\"commits\":[\"c1\"],\"contributors\":"
        + "[\"AUTHOR:EMAIL:a@x\"],\"filtered\":[{\"path\":\"web/package-lock.json\",\"reason\":\"LOCKFILE\"},"
        + "{\"path\":\"web/vendor/v.js\",\"reason\":\"GENERATED\"}],\"files\":[{\"path\":\"src/main/java/a/Svc.java\","
        + "\"category\":\"SOURCE\",\"added\":2,\"removed\":1,\"hunks\":1,\"technologies\":[\"framework:spring\","
        + "\"language:java\"]},{\"path\":\"src/main/java/a/New.java\",\"category\":\"SOURCE\",\"added\":1,\"removed\":1,"
        + "\"hunks\":1,\"oldPath\":\"Old.java\",\"technologies\":[\"language:java\"]}],\"reviews\":0,"
        + "\"technologies\":[\"framework:spring\",\"language:java\"]}");
  }

  @Test
  void skipWithReasonsWhenNothingIsLeft() {
    assertThat(run(db.mr(mr(List.of(file("yarn.lock", "+x"), file("A.java", "-a=1;\n+a = 1;"))))))
        .containsExactly("1/1 SKIP FORMATTING_ONLY,LOCKFILE 0 -");
    assertThat(run(db.mr(mr(List.of(file("yarn.lock", "+x"))))))
        .containsExactly("1/1 SKIP LOCKFILE 0 -"); // all-filtered twice: never a duplicate
    var none = mr(List.of());
    none.putNull("changes");
    assertThat(run(db.mr(none))).containsExactly("1/1 SKIP NO_CHANGES 0 -");
  }

  @Test
  void buildAndPlainDocsAreDeterministicOnly() {
    assertThat(run(db.mr(mr(List.of(file("pom.xml", "+<x/>"), file("README.md", "+typo"))))))
        .containsExactly("1/1 DETERMINISTIC_ONLY - 0 -");
  }

  @Test
  void smallSecurityConfigTestOnlyDesignDocAndReviewsAreKeptForAi() {
    String sec = "+spring.security.user: x";
    assertThat(run(db.mr(mr(List.of(file("app/application.yml", sec), file("README.md", "+typo"))))))
        .containsExactly("1/1 AI_ELIGIBLE - " + tokens(sec, "+typo") + " -");
    assertThat(run(db.mr(mr(List.of(file("src/test/java/ATest.java", "+@Test"))))))
        .containsExactly("1/1 AI_ELIGIBLE - 2 -");
    assertThat(run(db.mr(mr(List.of(file("docs/adr/1.md", "+use h2")))))).containsExactly("1/1 AI_ELIGIBLE - 2 -");
    long reviewOnly = db.mr(mr(List.of(), note("abcde", null, false), note("merged", null, true)));
    assertThat(run(reviewOnly)).containsExactly("1/1 AI_ELIGIBLE - 2 -");
    assertThat(JSON.readTree(db.facts(reviewOnly).get(0)).path("reviews").asInt()).isEqualTo(1);
  }

  @Test
  void largeMrIsDecomposedKeepingLineageAndReviews() {
    Extractor small = new Extractor(db.jdbc, new ExtractionProperties(4, List.of()));
    String a = "+1\n+2\n+3";
    String b = "+4\n+5";
    String c = "+6\n+7";
    long v = db.mr(mr(List.of(file("b/C.java", c), file("a/A.java", a), file("yarn.lock", "+x"), file("b/B.java", b)),
        note("general", null, false), note("on C", "b/C.java", false), note("on lock", "yarn.lock", false)));
    db.link(v, "AUTHOR", "EMAIL:a@x");
    small.extract(v);
    assertThat(db.rows(v)).containsExactly("1/2 AI_ELIGIBLE - " + tokens(a, "general", "on lock") + " -",
        "2/2 AI_ELIGIBLE - " + tokens(c, b, "on C") + " -");
    List<JsonNode> facts = db.facts(v).stream().map(JSON::readTree).toList();
    for (JsonNode f : facts) {
      assertThat(f.path("mergeRequestIid").asInt()).isEqualTo(7);
      assertThat(f.path("contributors").toString()).isEqualTo("[\"AUTHOR:EMAIL:a@x\"]");
      assertThat(f.path("commits").toString()).isEqualTo("[\"c1\"]");
    }
    assertThat(facts.get(0).path("filtered").toString()).isEqualTo("[{\"path\":\"yarn.lock\",\"reason\":\"LOCKFILE\"}]");
    assertThat(facts.get(1).has("filtered")).isFalse();
    assertThat(facts.get(0).path("reviews").asInt()).isEqualTo(2);
    assertThat(facts.get(1).path("files").findValuesAsString("path")).containsExactly("b/C.java", "b/B.java");
  }

  @Test
  void decomposesByDirectoryWithinTheCap() {
    Extractor e = new Extractor(null, new ExtractionProperties(4, List.of()));
    FileChange a1 = fc("a/1", 2);
    FileChange a2 = fc("a/2", 2);
    FileChange b1 = fc("b/1", 2);
    FileChange b2 = fc("b/2", 1);
    FileChange big = fc("c/big", 6);
    FileChange root = fc("r", 1);
    assertThat(e.decompose(List.of())).containsExactly(List.of());
    assertThat(e.decompose(List.of(a2, a1))).containsExactly(List.of(a2, a1));
    assertThat(e.decompose(List.of(b1, a1))).containsExactly(List.of(a1, b1));
    assertThat(e.decompose(List.of(a1, b1, b2))).containsExactly(List.of(a1), List.of(b1, b2));
    assertThat(e.decompose(List.of(big, b2))).containsExactly(List.of(b2), List.of(big));
    assertThat(e.decompose(List.of(big, fc("c/x", 1)))).containsExactly(List.of(big), List.of(fc("c/x", 1)));
    assertThat(e.decompose(List.of(a1, root))).containsExactly(List.of(root, a1));
    assertThat(e.decompose(List.of(fc("a/1", 3), fc("a/2", 3)))).containsExactly(List.of(fc("a/1", 3)), List.of(fc("a/2", 3)));
  }

  static FileChange fc(String path, int lines) {
    return new FileChange(path, path, false, "", List.of(), java.util.Collections.nCopies(lines, "x"), 1);
  }

  @Test
  void duplicateContentIsSkippedWithItsOriginal() {
    long first = db.mr(mr(List.of(file("A.java", SVC))));
    run(first);
    long original = db.count("SELECT MAX(id) FROM extraction_result");
    assertThat(run(db.mr(mr(List.of(file("A.java", SVC)))))).containsExactly("1/1 SKIP DUPLICATE 0 " + original);
    assertThat(run(db.mr(mr(List.of(file("A.java", SVC)))))).containsExactly("1/1 SKIP DUPLICATE 0 " + original);
    assertThat(run(db.mr(mr(List.of(file("B.java", SVC)))))).containsExactly("1/1 AI_ELIGIBLE - " + tokens(SVC) + " -");
    assertThat(run(db.mr(mr(List.of(file("A.java", SVC)), note("lgtm", null, false)))))
        .containsExactly("1/1 AI_ELIGIBLE - " + tokens(SVC, "lgtm") + " -");
  }

  @Test
  void resultsAreImmutablePerExtractorVersionAndANewVersionAppends() {
    long v = db.mr(mr(List.of(file("A.java", SVC))));
    assertThat(extractor.extract(v)).hasSize(1);
    String facts = db.facts(v).get(0);
    assertThat(extractor.extract(v)).isEmpty();
    assertThat(db.count("SELECT COUNT(*) FROM extraction_result")).isEqualTo(1);
    Extractor next = new Extractor(db.jdbc, new ExtractionProperties(1500, List.of()));
    assertThat(next.version()).isNotEqualTo(extractor.version());
    assertThat(next.extract(v)).hasSize(1);
    assertThat(db.facts(v)).containsExactly(facts, facts);
    assertThat(extractor.version()).matches("1\\.1\\.0-[0-9a-f]{12}")
        .isNotEqualTo(new Extractor(null, new ExtractionProperties(1499, List.of("**/vendor/**"))).version())
        .isEqualTo(new Extractor(null, new ExtractionProperties(1500, List.of("**/vendor/**"))).version());
  }
}
