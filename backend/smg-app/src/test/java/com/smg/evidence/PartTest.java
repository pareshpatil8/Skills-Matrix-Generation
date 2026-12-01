package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A part is read back from the stored extraction result and its version's payload. */
class PartTest {
  final EvidenceDb db = new EvidenceDb();

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void numbersNewSideLinesPerHunkSkippingRemovedLinesAndMarkers() {
    assertThat(Part.lines("@@ -1,2 +10,3 @@\n a\n-b\n+c\n\\ No newline at end of file\n@@ -9 +20 @@\n+d"))
        .isEqualTo(Map.of(10, " a", 11, "+c", 20, "+d"));
  }

  @Test
  void loadsFactsSpanAndProvenance() {
    Part p = db.part();
    assertThat(p.resultId()).isEqualTo(db.result);
    assertThat(p.versionId()).isEqualTo(db.version);
    assertThat(p.extractorVersion()).isEqualTo("x1");
    assertThat(p.inputFingerprint()).isEqualTo("a".repeat(64));
    assertThat(p.factsJson()).contains("\"files\"");
    assertThat(p.projectRef()).isEqualTo("g/a");
    assertThat(p.externalId()).isEqualTo("mr-7");
    assertThat(p.revision()).isEqualTo(3);
    assertThat(p.files().get(EvidenceDb.TEST).facts()).containsExactly("TEST", "language:java", "test:junit");
    assertThat(p.files().get(EvidenceDb.SOURCE).lines()).hasSize(5);
    assertThat(p.span(db.parsed(db.finding().put("lineFrom", 3).put("lineTo", 4))))
        .isEqualTo("  String bad = \"SELECT * FROM t WHERE id = \" + id;\n  void c() { consumer.commitSync(); }");
    assertThat(p.text()).contains("enable.auto.commit=false").contains("@Test").doesNotContain("class Repo")
        .doesNotContain("a=b").doesNotContain("old()");
  }

  @Test
  void aSpanNeedsAnAddedLineAndOnlyAddedLinesAreCited() {
    Part p = db.part();
    assertThat(p.adds(db.parsed(db.finding().put("lineFrom", 1).put("lineTo", 1)))).isFalse();
    assertThat(p.adds(db.parsed(db.finding().put("lineFrom", 5).put("lineTo", 5)))).isFalse();
    assertThat(p.adds(db.parsed(db.finding().put("lineFrom", 1).put("lineTo", 2)))).isTrue();
    assertThat(p.adds(db.parsed(db.finding().put("lineFrom", 4).put("lineTo", 5)))).isTrue();
    assertThat(p.span(db.parsed(db.finding().put("lineFrom", 1).put("lineTo", 2))))
        .isEqualTo("  String q = \"SELECT * FROM t WHERE id = ?\";");
    assertThat(new SpanCheck().check(db.parsed(db.finding().put("lineFrom", 1).put("lineTo", 1)), p))
        .isEqualTo("SPAN_NO_ADDED_LINE");
  }

  @Test
  void commentsAreRemovedFromTheSpanAndTheText() {
    String diff = "@@ -0,0 +1,2 @@\n+x(); // commitSync(\n+/* note */ y();";
    var changes = EvidenceDb.JSON.createObjectNode();
    changes.putObject("changes").putArray("changes").addObject().put("new_path", EvidenceDb.SOURCE).put("diff", diff);
    db.jdbc.sql("UPDATE source_object_version SET payload_json = ?").param(changes.toString()).update();
    Part p = db.part();
    assertThat(p.span(db.parsed(db.finding().put("lineFrom", 1).put("lineTo", 2)))).isEqualTo("x(); \n  y();");
    assertThat(p.text()).isEqualTo("x(); \n  y();\n\n");
  }

  @Test
  void theCompleteGitDiffReplacesATruncatedApiDiff() {
    var changes = EvidenceDb.JSON.createObjectNode();
    changes.putObject("changes").putArray("changes").addObject().put("new_path", EvidenceDb.SOURCE).put("diff", "");
    changes.put("git_diff", "diff --git a/" + EvidenceDb.SOURCE + " b/" + EvidenceDb.SOURCE + "\n--- a/x\n+++ b/"
        + EvidenceDb.SOURCE + "\n@@ -1 +1,2 @@\n ctx\n+added\n");
    db.jdbc.sql("UPDATE source_object_version SET payload_json = ?").param(changes.toString()).update();
    Part p = db.part();
    assertThat(p.files().get(EvidenceDb.SOURCE).lines()).containsEntry(1, " ctx").containsEntry(2, "+added");
    assertThat(p.span(db.parsed(db.finding().put("lineFrom", 1).put("lineTo", 2)))).isEqualTo("added");
  }

  @Test
  void aFileMissingFromThePayloadHasNoCitableLines() {
    db.jdbc.sql("UPDATE source_object_version SET payload_json = '{}'").update();
    assertThat(new SpanCheck().check(db.parsed(db.finding()), db.part())).isEqualTo("SPAN_OUT_OF_RANGE");
  }
}
