package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.node.ObjectNode;

/** Step 1: the finding contract is strict. */
class FindingTest {
  final EvidenceDb db = new EvidenceDb();

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void parsesAValidFindingIncludingBoundaryValues() {
    Finding f = db.parsed(db.finding());
    assertThat(f.path()).isEqualTo(EvidenceDb.SOURCE);
    assertThat(f.limitations()).isEmpty();
    assertThat(db.parsed(db.finding().put("lineFrom", 1).put("lineTo", 1).put("confidence", 0)).lineTo()).isEqualTo(1);
    assertThat(db.parsed(db.finding().put("confidence", 1)).confidence()).isEqualTo(1.0);
  }

  @Test
  void rejectsUnknownMissingNullAndOutOfRangeFields() {
    ObjectNode missing = db.finding();
    missing.remove("limitations");
    ObjectNode missingPrimitive = db.finding();
    missingPrimitive.remove("developerId");
    for (ObjectNode bad : new ObjectNode[] {db.finding().put("score", 9), missing, missingPrimitive,
        db.finding().putNull("action"), db.finding().putNull("lineFrom"), db.finding().put("action", " "),
        db.finding().put("lineFrom", 0), db.finding().put("lineFrom", 3), db.finding().put("lineFrom", 1.5),
        db.finding().put("confidence", -0.01), db.finding().put("confidence", 1.01)}) {
      assertThatThrownBy(() -> Finding.of(bad)).as(bad.toString()).isInstanceOf(JacksonException.class);
    }
  }

  @Test
  void acceptsOnlyTheExactFindingsEnvelope() {
    assertThat(Finding.findings("{\"findings\":[{},{}]}")).hasSize(2);
    assertThat(Finding.findings("{\"findings\":[]}")).isEmpty();
    assertThat(Finding.findings("{\"findings\":[],\"score\":3}")).isNull();
    assertThat(Finding.findings("{\"findings\":{}}")).isNull();
    assertThat(Finding.findings("{\"findings\":[]} trailing")).isNull();
    assertThat(Finding.findings("not json")).isNull();
  }
}
