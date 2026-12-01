package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.evidence.AttributionCheck.Link;
import com.smg.evidence.Validator.Accept;
import com.smg.evidence.Validator.Reject;
import com.smg.evidence.Validator.Versions;
import java.math.BigDecimal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/** Invariant 4: one unit per finding; quarantine and superseded rows never reach the accepted query. */
class EvidenceTest {
  final EvidenceDb db = new EvidenceDb();
  final Part part = db.part();
  final Versions versions = new Versions(db.config, "evidence-1", "v1");

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void acceptWritesObservationReferenceAttributionAndValidation() {
    long id = ValidatorTest.accept(db, part, db.finding(), "v1");
    assertThat(db.jdbc.sql("SELECT object_version_id || ' ' || claim_type || ' ' || extractor_version || ' ' || "
        + "model_config_id || ' ' || prompt_version || ' ' || validator_version || ' ' || COALESCE(TO_CHAR(supersedes_id), "
        + "'-') FROM technical_observation WHERE id = ?").param(id).query(String.class).single())
        .isEqualTo(db.version + " PARAMETERIZED_SQL x1 " + db.config + " evidence-1 v1 -");
    String facts = db.jdbc.sql("SELECT facts_json FROM technical_observation").query(String.class).single();
    assertThat(facts).isEqualTo("{\"contributionType\":\"AUTHOR\",\"technology\":\"language:java\",\"action\":"
        + "\"Binds the id as a JDBC placeholder\",\"complexityRationale\":\"simple\",\"corroboration\":"
        + "\"language:java\",\"confidence\":0.8,\"limitations\":\"\"}");
    assertThat(db.jdbc.sql("SELECT source_system || ' ' || project_ref || ' ' || object_external_id || ' ' || revision "
        + "|| ' ' || path || ' ' || line_from || '-' || line_to FROM evidence_reference WHERE observation_id = ?")
        .param(id).query(String.class).single()).isEqualTo("GITLAB g/a mr-7 3 " + EvidenceDb.SOURCE + " 1-2");
    assertThat(db.jdbc.sql("SELECT developer_id || ' ' || contribution_link_id || ' ' || confidence FROM "
        + "observation_attribution WHERE observation_id = ?").param(id).query(String.class).single())
        .isEqualTo(db.developer + " " + db.link + " 0.95");
    assertThat(db.jdbc.sql("SELECT outcome || ' ' || reason_codes_json || ' ' || validator_version FROM claim_validation "
        + "WHERE observation_id = ?").param(id).query(String.class).single()).isEqualTo("VERIFIED [] v1");
    assertThat(db.evidence.accepted(db.developer)).containsExactly(id);
    assertThat(db.evidence.existing(db.jdbc.sql("SELECT input_fingerprint FROM technical_observation")
        .query(String.class).single(), "x1", versions)).contains(id);
    assertThat(db.evidence.existing("b".repeat(64), "x1", versions)).isEmpty();
  }

  @Test
  void aFailureAfterTheObservationInsertRollsBackAllFourRows() {
    Accept bad = new Accept(db.parsed(db.finding()), "c".repeat(64), new Link(999_999, BigDecimal.ONE));
    assertThatThrownBy(() -> db.evidence.accept(part, bad, versions))
        .isInstanceOf(DataIntegrityViolationException.class);
    for (String t : new String[] {"technical_observation", "evidence_reference", "observation_attribution",
        "claim_validation"}) {
      assertThat(db.count(t)).as(t).isZero();
    }
  }

  @Test
  void aCorrectionAppendsAndSupersedesTheCurrentObservation() {
    long v1 = ValidatorTest.accept(db, part, db.finding(), "v1");
    long v2 = ValidatorTest.accept(db, part, db.finding(), "v2");
    long v3 = ValidatorTest.accept(db, part, db.finding(), "v3");
    assertThat(db.jdbc.sql("SELECT id, supersedes_id FROM technical_observation ORDER BY id")
        .query((rs, n) -> rs.getLong(1) + ">" + rs.getObject(2)).list())
        .containsExactly(v1 + ">null", v2 + ">" + v1, v3 + ">" + v2);
    assertThat(db.evidence.accepted(db.developer)).containsExactly(v3);
  }

  @Test
  void quarantineWritesTheFindingAndItsOutcomeAndNeverReachesTheAcceptedQuery() {
    long id = db.evidence.quarantine(db.attempt, new Reject("UNVERIFIABLE", "CLAIM_TYPE_UNKNOWN", "{\"a\":1}"), "v1");
    assertThat(db.jdbc.sql("SELECT attempt_id || ' ' || reason || ' ' || finding_json FROM quarantined_finding "
        + "WHERE id = ?").param(id).query(String.class).single()).isEqualTo(db.attempt + " CLAIM_TYPE_UNKNOWN {\"a\":1}");
    assertThat(db.jdbc.sql("SELECT outcome || ' ' || reason_codes_json || ' ' || validator_version FROM claim_validation "
        + "WHERE quarantined_id = ?").param(id).query(String.class).single())
        .isEqualTo("UNVERIFIABLE [\"CLAIM_TYPE_UNKNOWN\"] v1");
    assertThat(db.evidence.accepted(db.developer)).isEmpty();
  }

  @Test
  void quarantiningTheSameFindingAgainStoresItOnce() {
    Reject r = new Reject("QUARANTINED", "INSUFFICIENT", "{\"a\":1}");
    long id = db.evidence.quarantine(db.attempt, r, "v1");
    assertThat(db.evidence.quarantine(db.attempt, r, "v1")).isEqualTo(id);
    assertThat(db.count("quarantined_finding")).isEqualTo(1);
    assertThat(db.count("claim_validation")).isEqualTo(1);
    assertThat(db.evidence.quarantine(db.attempt, new Reject("QUARANTINED", "INSUFFICIENT", "{\"a\":2}"), "v1"))
        .isNotEqualTo(id);
    assertThat(db.evidence.quarantine(db.attempt, new Reject("QUARANTINED", "SPAN_NO_ADDED_LINE", "{\"a\":1}"), "v1"))
        .isNotEqualTo(id);
    long other = db.attempt(db.jdbc.sql("SELECT task_id FROM task_attempt WHERE id = ?").param(db.attempt)
        .query(Long.class).single(), db.config);
    assertThat(db.evidence.quarantine(other, r, "v1")).isNotEqualTo(id);
    assertThat(db.count("quarantined_finding")).isEqualTo(4);
  }

  @Test
  void theDatabaseRefusesADuplicateQuarantineRow() {
    String sql = "INSERT INTO quarantined_finding (attempt_id, reason, finding_json, finding_fingerprint) "
        + "VALUES (?, 'r', '{}', 'f')";
    db.jdbc.sql(sql).param(db.attempt).update();
    assertThatThrownBy(() -> db.jdbc.sql(sql).param(db.attempt).update()).isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void schemaRejectsAValidationWithoutOrWithBothSubjectsAndUnknownOutcomes() {
    for (String sql : new String[] {
        "INSERT INTO claim_validation (outcome, reason_codes_json, validator_version) VALUES ('QUARANTINED', '[]', 'v')",
        "INSERT INTO claim_validation (quarantined_id, outcome, reason_codes_json, validator_version) "
            + "VALUES (1, 'MAYBE', '[]', 'v')"}) {
      assertThatThrownBy(() -> db.jdbc.sql(sql).update()).isInstanceOf(DataIntegrityViolationException.class);
    }
  }
}
