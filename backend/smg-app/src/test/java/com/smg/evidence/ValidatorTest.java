package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.evidence.Validator.Accept;
import com.smg.evidence.Validator.Reject;
import com.smg.evidence.Validator.Reuse;
import com.smg.evidence.Validator.Versions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** The pipeline runs the steps in DRD order and stops at the first failure. */
class ValidatorTest {
  final EvidenceDb db = new EvidenceDb();
  final Part part = db.part();
  final Versions versions = new Versions(db.config, "evidence-1", Validator.VERSION);
  final Validator validator = new Validator(db.jdbc, db.evidence);

  @AfterEach
  void close() {
    db.close();
  }

  /** Validates and accepts a finding under the given validator version; returns the observation id. */
  static long accept(EvidenceDb db, Part part, ObjectNode finding, String validatorVersion) {
    Versions v = new Versions(db.config, "evidence-1", validatorVersion);
    return db.evidence.accept(part, (Accept) new Validator(db.jdbc, db.evidence).validate(finding, part, v), v);
  }

  Reject reject(ObjectNode finding) {
    return (Reject) validator.validate(finding, part, versions);
  }

  @Test
  void acceptsAValidFindingWithItsFingerprintAndBestLink() {
    Accept a = (Accept) validator.validate(db.finding(), part, versions);
    assertThat(a.finding().claimType()).isEqualTo("PARAMETERIZED_SQL");
    assertThat(a.fingerprint()).hasSize(64);
    assertThat(a.link().id()).isEqualTo(db.link);
    Accept other = (Accept) validator.validate(db.finding().put("lineTo", 3).put("claimType", "SQL_STRING_CONCATENATION")
        .put("lineFrom", 3).put("lineTo", 4), part, versions);
    assertThat(other.fingerprint()).isNotEqualTo(a.fingerprint());
  }

  @Test
  void firstFailingStepDecidesTheOutcome() {
    assertThat(reject(db.finding().put("bogus", 1))).isEqualTo(new Reject("QUARANTINED", "SCHEMA_INVALID", "{}"));
    Reject r = reject(db.finding().put("competencyId", 999).put("path", "Nope.java"));
    assertThat(r.reason()).isEqualTo("TAXONOMY_UNKNOWN");
    assertThat(r.findingJson()).contains("\"competencyId\":999").doesNotContain("SELECT");
    assertThat(reject(db.finding().put("path", "Nope.java").put("developerId", 999)).reason())
        .isEqualTo("SOURCE_NOT_FOUND");
    assertThat(reject(db.finding().put("developerId", 999).put("technology", "x")).reason())
        .isEqualTo("ATTRIBUTION_UNRESOLVED");
    assertThat(reject(db.finding().put("technology", "x").put("lineFrom", 2).put("lineTo", 2))).extracting(Reject::outcome, Reject::reason)
        .containsExactly("QUARANTINED", "NOT_CORROBORATED");
    assertThat(reject(db.finding().put("claimType", "MAGIC").put("lineFrom", 2).put("lineTo", 2))).extracting(Reject::outcome,
        Reject::reason).containsExactly("UNVERIFIABLE", "CLAIM_TYPE_UNKNOWN");
    assertThat(reject(db.finding().put("action", "short")).reason()).isEqualTo("INSUFFICIENT");
  }

  @Test
  void aSpanOfContextLinesOnlyIsQuarantined() {
    assertThat(reject(db.finding().put("lineFrom", 5).put("lineTo", 5).put("developerId", 999)).reason())
        .isEqualTo("SPAN_NO_ADDED_LINE");
  }

  @Test
  void sameFindingUnderSameVersionsIsReusedAndAnOppositeClaimIsContradicted() {
    long id = accept(db, part, db.finding(), Validator.VERSION);
    assertThat(validator.validate(db.finding(), part, versions)).isEqualTo(new Reuse(id));
    Reject r = reject(db.finding().put("claimType", "SQL_STRING_CONCATENATION").put("lineFrom", 2).put("lineTo", 3));
    assertThat(r.outcome()).isEqualTo("CONTRADICTED");
    assertThat(r.reason()).isEqualTo("CONTRADICTED");
    assertThat(r.findingJson()).contains("SQL_STRING_CONCATENATION");
  }
}
