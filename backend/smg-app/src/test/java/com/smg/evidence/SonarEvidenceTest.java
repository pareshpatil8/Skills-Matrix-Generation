package com.smg.evidence;

import static com.smg.evidence.SonarFixture.SHA;
import static com.smg.evidence.SonarFixture.fixed;
import static com.smg.evidence.SonarFixture.issue;
import static com.smg.evidence.SonarFixture.mr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * T41 (DRD §6.2, §39): a fixed issue is credited to the author of the merge request whose commit is the closing
 * analysis revision, never to the issue's author; anything less is a FIX_ATTRIBUTION limitation, not an observation.
 */
class SonarEvidenceTest {
  static final OffsetDateTime T = OffsetDateTime.of(2026, 3, 1, 10, 0, 0, 0, ZoneOffset.ofHours(2));
  final EvidenceDb db = new EvidenceDb();
  final long project = db.jdbc.sql("SELECT id FROM gitlab_project").query(Long.class).single();
  final SonarFixture sonar = new SonarFixture(db.jdbc, project, "sq");
  final SonarEvidence evidence = new SonarEvidence(db.jdbc, db.txm);

  @AfterEach
  void close() {
    db.close();
  }

  List<String> observations() {
    return db.jdbc.sql("SELECT o.claim_type || ' ' || a.developer_id FROM technical_observation o "
        + "JOIN observation_attribution a ON a.observation_id = o.id ORDER BY o.id").query(String.class).list();
  }

  String fixAttribution() {
    return db.jdbc.sql("SELECT status || ' ' || object_count || ' ' || COALESCE(note, '-') FROM sonar_coverage "
        + "WHERE evidence = 'FIX_ATTRIBUTION'").query(String.class).single();
  }

  static String sha(int n) {
    return String.format("%040x", n);
  }

  /** Ann's code carries the issue (SCM blame); Bob's merged MR is the closing analysis revision: Bob is credited. */
  @Test
  void theRemediatingMergeRequestAuthorIsCreditedNotTheIssueAuthor() {
    sonar.verify(db.developer, "ann@x");
    long mr = sonar.mergeRequest(mr("merged", SHA, null, sha(1)), db.otherDeveloper);
    sonar.analysis("A1", T, SHA);
    long version = sonar.revision(fixed("I1", "VULNERABILITY", "ann@x", T), T);
    assertThat(evidence.observe()).isOne();
    assertThat(db.jdbc.sql("SELECT o.object_version_id || ' ' || o.claim_type || ' ' || o.extractor_version || ' ' "
        + "|| o.prompt_version || ' ' || o.validator_version || ' ' || m.model_identifier || ' ' || o.facts_json "
        + "FROM technical_observation o JOIN model_config_version m ON m.id = o.model_config_id").query(String.class)
        .single()).isEqualTo(version + " SONAR_SECURITY_FIX sonar-rules-1 sonar-rules-1 sonar-rules-1 deterministic "
            + "{\"technology\":\"sonar:java\",\"rule\":\"java:S2077\",\"issue\":\"I1\",\"quality\":\"SECURITY\","
            + "\"revision\":\"" + SHA + "\"}");
    assertThat(db.jdbc.sql("SELECT a.developer_id || ' ' || l.object_version_id || ' ' || l.role || ' ' || l.provenance "
        + "|| ' ' || a.confidence FROM observation_attribution a JOIN contribution_link l "
        + "ON l.id = a.contribution_link_id").query(String.class).single())
        .isEqualTo(db.otherDeveloper + " " + mr + " AUTHOR GITLAB_USER 1.00");
    assertThat(db.jdbc.sql("SELECT outcome || ' ' || reason_codes_json || ' ' || validator_version "
        + "FROM claim_validation").query(String.class).single()).isEqualTo("VERIFIED [] sonar-rules-1");
    assertThat(fixAttribution()).isEqualTo("AVAILABLE 0 -");
    // PR-F014: unchanged data, then a new revision of the same fixed issue, add nothing
    assertThat(evidence.observe()).isZero();
    sonar.revision(fixed("I1", "VULNERABILITY", "ann@x", T).put("updateDate", "later"), T.plusDays(1));
    assertThat(evidence.observe()).isZero();
    assertThat(observations()).containsExactly("SONAR_SECURITY_FIX " + db.otherDeveloper);
    assertThat(db.count("claim_validation")).isOne();
    assertThat(db.jdbc.sql("SELECT COUNT(*) FROM model_config_version WHERE model_identifier = 'deterministic'")
        .query(Long.class).single()).isOne();
  }

  @Test
  void theRemediatingCommitMayBeTheMergeTheSquashOrAnyCommitOfTheMergeRequest() {
    sonar.mergeRequest(mr("merged", sha(1), sha(9), sha(9)), db.developer);
    sonar.mergeRequest(mr("merged", sha(8), sha(2), sha(8)), db.developer);
    sonar.mergeRequest(mr("merged", sha(7), null, sha(3)), db.developer);
    for (int i = 1; i <= 3; i++) {
      sonar.analysis("A" + i, T.plusHours(i), sha(i));
      sonar.revision(fixed("I" + i, "BUG", "someone@x", T.plusHours(i)), T);
    }
    assertThat(evidence.observe()).isEqualTo(3);
    assertThat(observations()).containsOnly("SONAR_RELIABILITY_FIX " + db.developer).hasSize(3);
  }

  /** Each missing link of the chain is a counted limitation reason; none becomes an observation. */
  @Test
  void aFixWithoutLinkedRemediationEvidenceIsALimitationNotAnObservation() {
    sonar.verify(db.developer, "ann@x");
    sonar.revision(issue("I1", "BUG", "FIXED", "ann@x"), T); // no closeDate
    sonar.revision(issue("I2", "BUG", "FIXED", "ann@x").put("closeDate", "yesterday"), T);
    sonar.revision(fixed("I3", "BUG", "ann@x", T.plusHours(1)), T); // no analysis at that date
    sonar.analysis("A4", T.plusHours(2), null); // the server exposes no revision
    sonar.revision(fixed("I4", "BUG", "ann@x", T.plusHours(2)), T);
    sonar.analysis("A5", T.plusHours(3), "abc123");
    sonar.revision(fixed("I5", "BUG", "ann@x", T.plusHours(3)), T);
    sonar.analysis("A6", T.plusHours(4), sha(6)); // no merge request carries it
    sonar.revision(fixed("I6", "BUG", "ann@x", T.plusHours(4)), T);
    sonar.analysis("A7", T.plusHours(5), sha(7));
    sonar.mergeRequest(mr("opened", sha(7), null, sha(7)), db.otherDeveloper);
    sonar.revision(fixed("I7", "BUG", "ann@x", T.plusHours(5)), T);
    sonar.analysis("A8", T.plusHours(6), sha(8));
    sonar.mergeRequest(mr("merged", sha(8), null, sha(1)), db.otherDeveloper);
    sonar.mergeRequest(mr("merged", sha(2), null, sha(8)), db.otherDeveloper);
    sonar.revision(fixed("I8", "BUG", "ann@x", T.plusHours(6)), T);
    sonar.analysis("A9", T.plusHours(7), sha(9));
    sonar.mergeRequest(mr("merged", sha(9), null, sha(9)), null);
    sonar.revision(fixed("I9", "BUG", "ann@x", T.plusHours(7)), T);
    sonar.analysis("A10", T.plusHours(8), sha(10));
    sonar.mergeRequest(mr("merged", sha(10), null, sha(10)), db.developer);
    sonar.revision(fixed("I10", "BUG", "ann@x", T.plusHours(8)), T);
    sonar.analysis("A11", T.plusHours(9), sha(11));
    var other = mr("merged", sha(3), null, sha(3));
    other.putObject("diff_refs").put("base_sha", sha(11)); // mentioned, but not one of the MR's commits
    sonar.mergeRequest(other, db.otherDeveloper);
    sonar.revision(fixed("I11", "BUG", "ann@x", T.plusHours(9)), T);
    assertThat(evidence.observe()).isZero();
    assertThat(observations()).isEmpty();
    assertThat(fixAttribution()).isEqualTo("UNAVAILABLE 11 " + SonarEvidence.NO_FIX_ATTRIBUTION
        + "{AMBIGUOUS_MERGE_REQUEST=1, AUTHOR_INTRODUCED=1, NO_ANALYSIS=3, NO_MERGE_REQUEST=3, NO_REVISION=2, "
        + "UNATTRIBUTED=1}");
    // the merge request is collected later: the next pass credits it and the limitation shrinks
    sonar.mergeRequest(mr("merged", sha(6), null, sha(6)), db.otherDeveloper);
    assertThat(evidence.observe()).isOne();
    assertThat(observations()).containsExactly("SONAR_RELIABILITY_FIX " + db.otherDeveloper);
    assertThat(fixAttribution()).startsWith("UNAVAILABLE 10 ").contains("NO_MERGE_REQUEST=2");
  }

  /** An earlier revision without the link does not leave a limitation once a later revision is credited. */
  @Test
  void aLaterCreditedRevisionClearsTheEarlierGap() {
    sonar.mergeRequest(mr("merged", SHA, null, SHA), db.otherDeveloper);
    sonar.analysis("A1", T, SHA);
    sonar.revision(issue("I1", "BUG", "FIXED", "ann@x"), T);
    sonar.revision(fixed("I1", "BUG", "ann@x", T), T);
    assertThat(evidence.observe()).isOne();
    assertThat(fixAttribution()).isEqualTo("AVAILABLE 0 -");
  }

  /** R6 #2: a squash MR whose AUTHOR links name two developers is ambiguous, so nobody is credited. */
  @Test
  void aMergeRequestWithSeveralAuthorsIsAmbiguousAndOneAuthorTwiceIsNot() {
    long squash = sonar.mergeRequest(mr("merged", sha(1), sha(1), sha(1)), db.otherDeveloper);
    author(squash, db.developer, "0.60");
    long repeated = sonar.mergeRequest(mr("merged", sha(2), null, sha(2)), db.otherDeveloper);
    author(repeated, db.otherDeveloper, "0.60");
    sonar.analysis("A1", T, sha(1));
    sonar.revision(fixed("I1", "BUG", "x@x", T), T);
    sonar.analysis("A2", T.plusHours(1), sha(2));
    sonar.revision(fixed("I2", "BUG", "x@x", T.plusHours(1)), T);
    assertThat(evidence.observe()).isOne();
    assertThat(observations()).containsExactly("SONAR_RELIABILITY_FIX " + db.otherDeveloper);
    assertThat(fixAttribution()).isEqualTo("UNAVAILABLE 1 " + SonarEvidence.NO_FIX_ATTRIBUTION + "{AMBIGUOUS_AUTHOR=1}");
  }

  void author(long version, long developer, String confidence) {
    db.jdbc.sql("INSERT INTO contribution_link (object_version_id, developer_id, actor_key, role, provenance, "
        + "confidence) VALUES (?, ?, ?, 'AUTHOR', 'COMMIT_METADATA', " + confidence + ")")
        .params(version, developer, "DEV:" + developer).update();
  }

  /** R6 #6: an issue a concurrent extraction observed first is skipped; the other candidates still go through. */
  @Test
  void aConcurrentDuplicateObservationIsSkipped() {
    sonar.mergeRequest(mr("merged", SHA, null, SHA), db.otherDeveloper);
    sonar.analysis("A1", T, SHA);
    sonar.revision(fixed("I1", "BUG", "x@x", T), T);
    sonar.revision(fixed("I2", "BUG", "x@x", T), T);
    JdbcClient racing = spy(db.jdbc);
    doThrow(new DuplicateKeyException("uq_observation_input")).doCallRealMethod().when(racing)
        .sql(startsWith("INSERT INTO technical_observation"));
    assertThat(new SonarEvidence(racing, db.txm).observe()).isOne();
    assertThat(observations()).containsExactly("SONAR_RELIABILITY_FIX " + db.otherDeveloper);
    assertThat(fixAttribution()).isEqualTo("AVAILABLE 0 -");
  }

  /** T46: each issue revision is classified once; revisions a concurrent pass classified first leave the rest to this one. */
  @Test
  void aConcurrentClassificationLeavesTheRestToThisPass() {
    sonar.mergeRequest(mr("merged", SHA, null, SHA), db.otherDeveloper);
    sonar.analysis("A1", T, SHA);
    sonar.revision(fixed("I1", "BUG", "x@x", T), T);
    JdbcClient racing = spy(db.jdbc);
    doThrow(new DuplicateKeyException("pk_sonar_issue_scan")).doCallRealMethod().when(racing)
        .sql(startsWith("INSERT INTO sonar_issue_scan"));
    assertThat(new SonarEvidence(racing, db.txm).observe()).isOne();
    assertThat(evidence.observe()).isZero();
    assertThat(db.count("sonar_issue_scan")).isOne();
  }

  @Test
  void anOpenOrUnfixedIssueEarnsNoCredit() {
    sonar.mergeRequest(mr("merged", SHA, null, SHA), db.otherDeveloper);
    sonar.analysis("A1", T, SHA);
    sonar.revision(issue("I1", "BUG", null, "ann@x").put("closeDate", SonarFixture.SONAR_TIME.format(T)), T);
    sonar.revision(issue("I2", "BUG", "WONTFIX", "ann@x").put("closeDate", SonarFixture.SONAR_TIME.format(T)), T);
    assertThat(evidence.observe()).isZero();
    assertThat(observations()).isEmpty();
    assertThat(db.count("sonar_coverage")).isZero();
  }

  @Test
  void theSoftwareQualityComesFromTheTypeOrElseTheFirstImpact() {
    sonar.mergeRequest(mr("merged", SHA, null, SHA), db.otherDeveloper);
    sonar.analysis("A1", T, SHA);
    sonar.revision(fixed("I1", "BUG", "x@x", T), T);
    sonar.revision(fixed("I2", "CODE_SMELL", "x@x", T), T);
    var impact = fixed("I3", null, "x@x", T);
    impact.putArray("impacts").addObject().put("softwareQuality", "SECURITY");
    sonar.revision(impact, T);
    var hotspot = fixed("I4", "SECURITY_HOTSPOT", "x@x", T);
    hotspot.putArray("impacts").addObject().put("softwareQuality", "RELIABILITY");
    sonar.revision(hotspot, T);
    sonar.revision(fixed("I5", "SECURITY_HOTSPOT", "x@x", T), T);
    var unknown = fixed("I6", null, "x@x", T);
    unknown.putArray("impacts").addObject().put("softwareQuality", "PORTABILITY");
    sonar.revision(unknown, T);
    assertThat(evidence.observe()).isEqualTo(4);
    String bob = " " + db.otherDeveloper;
    assertThat(observations()).containsExactly("SONAR_RELIABILITY_FIX" + bob, "SONAR_MAINTAINABILITY_FIX" + bob,
        "SONAR_SECURITY_FIX" + bob, "SONAR_RELIABILITY_FIX" + bob);
    assertThat(Evidence.CLAIM_TYPES).contains("SONAR_SECURITY_FIX", "SONAR_RELIABILITY_FIX",
        "SONAR_MAINTAINABILITY_FIX", "UNIT_TEST_ADDED").hasSize(ClaimValidators.REGISTRY.size() + 3);
  }

  /** CR-05: coverage is per project, so no developer observation; the limitation is recorded once per project. */
  @Test
  void perDeveloperCoverageIsALimitationNotAnObservation() {
    sonar.coverage("MEASURES", "UNAVAILABLE");
    sonar.coverage("ISSUES", "AVAILABLE");
    SonarFixture other = new SonarFixture(db.jdbc, project, "sq2");
    other.coverage("MEASURES", "AVAILABLE");
    evidence.observe();
    evidence.observe();
    assertThat(db.jdbc.sql("SELECT project_key || ' ' || status || ' ' || object_count || ' ' || note "
        + "FROM sonar_coverage WHERE evidence = 'DEVELOPER_COVERAGE' ORDER BY project_key").query(String.class).list())
        .containsExactly("sq UNAVAILABLE 0 " + SonarEvidence.NO_DEVELOPER_COVERAGE,
            "sq2 UNAVAILABLE 0 " + SonarEvidence.NO_DEVELOPER_COVERAGE);
    assertThat(db.count("technical_observation")).isZero();
  }
}
