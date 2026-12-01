package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** Steps 2 to 7, each passing and failing on its own. */
class ChecksTest {
  final EvidenceDb db = new EvidenceDb();
  final Part part = db.part();

  @AfterEach
  void close() {
    db.close();
  }

  String run(Check check, ObjectNode finding) {
    return check.check(db.parsed(finding), part);
  }

  @Test
  void taxonomyNeedsTheCompetencyInTheActiveVersion() {
    TaxonomyCheck c = new TaxonomyCheck(db.jdbc);
    assertThat(run(c, db.finding())).isNull();
    assertThat(run(c, db.finding().put("competencyId", 999))).isEqualTo("TAXONOMY_UNKNOWN");
    assertThat(run(c, db.finding().put("taxonomyVersionId", 999))).isEqualTo("TAXONOMY_UNKNOWN");
    db.jdbc.sql("UPDATE taxonomy_version SET status = 'DRAFT', active_slot = NULL, approved_by = NULL, activated_at = NULL").update();
    assertThat(run(c, db.finding())).isEqualTo("TAXONOMY_UNKNOWN");
  }

  @Test
  void spanNeedsThisVersionAKnownPathAndLinesInTheDiff() {
    SpanCheck c = new SpanCheck();
    assertThat(run(c, db.finding().put("lineFrom", 1).put("lineTo", 5))).isNull();
    assertThat(run(c, db.finding().put("objectVersionId", db.version + 1))).isEqualTo("SOURCE_NOT_FOUND");
    assertThat(run(c, db.finding().put("path", "Other.java"))).isEqualTo("SOURCE_NOT_FOUND");
    assertThat(run(c, db.finding().put("lineTo", 6))).isEqualTo("SPAN_OUT_OF_RANGE");
  }

  @Test
  void attributionNeedsALinkOfThatDeveloperAndRoleOnTheVersion() {
    AttributionCheck c = new AttributionCheck(db.jdbc);
    assertThat(run(c, db.finding())).isNull();
    assertThat(c.link(db.parsed(db.finding()), part).orElseThrow())
        .isEqualTo(new AttributionCheck.Link(db.link, new BigDecimal("0.95")));
    assertThat(run(c, db.finding().put("contributionType", "REVIEWER"))).isEqualTo("ATTRIBUTION_UNRESOLVED");
    assertThat(run(c, db.finding().put("developerId", db.otherDeveloper).put("contributionType", "REVIEWER")))
        .isNull();
    assertThat(run(c, db.finding().put("developerId", 999))).isEqualTo("ATTRIBUTION_UNRESOLVED");
    db.jdbc.sql("UPDATE contribution_link SET ambiguity_reason = 'TWO_USERS' WHERE id = ?").param(db.link).update();
    assertThat(c.link(db.parsed(db.finding()), part).orElseThrow().id()).as("the unambiguous link").isNotEqualTo(db.link);
    db.jdbc.sql("UPDATE contribution_link SET ambiguity_reason = 'TWO_USERS'").update();
    assertThat(run(c, db.finding())).isEqualTo("ATTRIBUTION_UNRESOLVED");
  }

  @Test
  void corroborationNeedsAFileFactAndASupportedTypedClaim() {
    CorroborationCheck c = new CorroborationCheck();
    assertThat(run(c, db.finding())).isNull();
    assertThat(run(c, db.finding().put("technology", "SOURCE"))).isNull();
    assertThat(run(c, db.finding().put("technology", "framework:spring"))).isEqualTo("NOT_CORROBORATED");
    assertThat(run(c, db.finding().put("claimType", "USES_AI_MAGIC"))).isEqualTo("CLAIM_TYPE_UNKNOWN");
    assertThat(run(c, db.finding().put("lineFrom", 3).put("lineTo", 4))).isEqualTo("CLAIM_NOT_SUPPORTED");
    assertThat(run(c, db.finding().put("claimType", "KAFKA_MANUAL_COMMIT").put("lineFrom", 4).put("lineTo", 5)))
        .isNull();
  }

  @Test
  void commentsEarnNoCorroboration() {
    String diff = "@@ -1 +1,3 @@\n x\n+// consumer.commitSync(\n+// enable.auto.commit=false";
    var changes = EvidenceDb.JSON.createObjectNode();
    changes.putObject("changes").putArray("changes").addObject().put("new_path", EvidenceDb.SOURCE).put("diff", diff);
    db.jdbc.sql("UPDATE source_object_version SET payload_json = ?").param(changes.toString()).update();
    assertThat(new CorroborationCheck().check(db.parsed(db.finding().put("claimType", "KAFKA_MANUAL_COMMIT")
        .put("lineFrom", 2).put("lineTo", 3)), db.part())).isEqualTo("CLAIM_NOT_SUPPORTED");
  }

  @Test
  void sufficiencyNeedsTwoLinesAndATwentyCharacterAction() {
    SufficiencyCheck c = new SufficiencyCheck();
    assertThat(run(c, db.finding().put("action", "12345678901234567890"))).isNull();
    assertThat(run(c, db.finding().put("action", "1234567890123456789  "))).isEqualTo("INSUFFICIENT");
    assertThat(run(c, db.finding().put("lineTo", 1))).isEqualTo("INSUFFICIENT");
  }

  @Test
  void contradictionIsAnOppositeClaimOnOverlappingCurrentLines() {
    ConflictCheck c = new ConflictCheck(db.jdbc);
    ObjectNode concat = db.finding().put("claimType", "SQL_STRING_CONCATENATION").put("lineFrom", 2).put("lineTo", 3);
    assertThat(run(c, concat)).isNull();
    long id = ValidatorTest.accept(db, part, db.finding(), "v1"); // PARAMETERIZED_SQL on lines 1-2
    assertThat(run(c, concat)).isEqualTo("CONTRADICTED");
    assertThat(run(c, db.finding().put("claimType", "SQL_STRING_CONCATENATION").put("lineFrom", 3).put("lineTo", 4)))
        .isNull();
    assertThat(run(c, db.finding().put("claimType", "SQL_STRING_CONCATENATION").put("lineFrom", 1).put("lineTo", 1)))
        .isEqualTo("CONTRADICTED");
    assertThat(run(c, concat.put("path", EvidenceDb.TEST))).isNull();
    assertThat(run(c, db.finding())).as("same type is no contradiction").isNull();
    ValidatorTest.accept(db, part, db.finding(), "v2"); // supersedes the v1 observation
    assertThat(db.jdbc.sql("SELECT supersedes_id FROM technical_observation WHERE validator_version = 'v2'")
        .query(Long.class).single()).isEqualTo(id);
    assertThat(run(c, db.finding().put("claimType", "SQL_STRING_CONCATENATION"))).isEqualTo("CONTRADICTED");
  }
}
