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
        .isEqualTo("+  String bad = \"SELECT * FROM t WHERE id = \" + id;\n+  void c() { consumer.commitSync(); }");
    assertThat(p.text()).contains("+enable.auto.commit=false").contains("+@Test").contains(" class Repo {");
  }

  @Test
  void aFileMissingFromThePayloadHasNoCitableLines() {
    db.jdbc.sql("UPDATE source_object_version SET payload_json = '{}'").update();
    assertThat(new SpanCheck().check(db.parsed(db.finding()), db.part())).isEqualTo("SPAN_OUT_OF_RANGE");
  }
}
