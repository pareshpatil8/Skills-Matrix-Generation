package com.smg.scoring;

import static com.smg.evidence.SonarFixture.SHA;
import static com.smg.evidence.SonarFixture.fixed;
import static com.smg.evidence.SonarFixture.issue;
import static com.smg.evidence.SonarFixture.mr;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.smg.assessment.TestRuns;
import com.smg.evidence.SonarEvidence;
import com.smg.evidence.SonarFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.TaskEngine;
import com.smg.publication.Publication;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** T41: Sonar observations reach SCORE through the run's frozen GitLab project scope (PR-F010, PR-F021). */
class SonarScoringTest {
  static final OffsetDateTime T1 = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
  static final String RULES = ScoringDb.RULES.replace("}]", "},{\"claimType\":\"SONAR_SECURITY_FIX\","
      + "\"technology\":\"sonar:java\",\"dimension\":\"RESILIENCE_SECURITY\",\"weight\":2,\"indicators\":[\"C/A\"]}]");

  final ScoringDb db = new ScoringDb();
  final ScoringTask task = new ScoringTask(db.jdbc, db.txm, mock(TaskEngine.class), mock(JobService.class),
      mock(Publication.class), Clock.systemUTC());
  final SonarEvidence evidence = new SonarEvidence(db.jdbc, db.txm);
  final Methodology methodology = Methodology.load(db.jdbc, db.methodology("sonar",
      ScoringDb.params(RULES, ScoringDb.GATE, ScoringDb.WEIGHTS)));

  @AfterEach
  void close() {
    db.close();
  }

  List<String> scores(long run) {
    return db.jdbc.sql("SELECT d.username || ' ' || c.code || ' ' || COALESCE(TO_CHAR(s.proficiency), 'NULL') || ' ' "
        + "|| s.evidence_state FROM competency_score s JOIN developer d ON d.id = s.developer_id "
        + "JOIN competency c ON c.id = s.competency_id WHERE s.scope_key = ? ORDER BY d.username, c.code")
        .param("test-" + run).query(String.class).list();
  }

  long score(long run) {
    task.score(methodology, run, T1.plusDays(run));
    return run;
  }

  /**
   * A fixed issue credits the author of the remediating MR (GitLab confidence), not the issue's author; a still-open
   * (introduced) issue credits nobody; re-runs add nothing.
   */
  @Test
  void aFixRaisesTheRemediatingAuthorsScoreAndTheIssueAuthorGetsNoCredit() {
    db.observation(db.source(db.project1), "UNIT_TEST_ADDED", db.ann, 1, "VERIFIED");
    db.observation(db.source(db.project1), "PARAMETERIZED_SQL", db.ann, 1, "VERIFIED");
    db.observation(db.source(db.project1), "UNIT_TEST_ADDED", db.bob, 1, "VERIFIED");
    long before = score(TestRuns.scoped(db.jdbc, 1));
    SonarFixture sonar = new SonarFixture(db.jdbc, db.project1, "sq");
    sonar.verify(db.ann, "ann@x");
    sonar.verify(db.bob, "bob@x");
    sonar.mergeRequest(mr("merged", SHA, null, SHA), db.ann);
    sonar.analysis("A1", ScoringDb.EVENT_TIME, SHA);
    sonar.revision(fixed("I1", "VULNERABILITY", "bob@x", ScoringDb.EVENT_TIME), ScoringDb.EVENT_TIME);
    sonar.revision(issue("I2", "VULNERABILITY", null, "bob@x"), ScoringDb.EVENT_TIME);
    assertThat(evidence.observe()).isOne();
    long after = score(TestRuns.scoped(db.jdbc, 2));
    assertThat(scores(before)).containsExactly("ann C 3.75 VERIFIED",
        "ann D NULL INSUFFICIENT", "bob C NULL INSUFFICIENT");
    assertThat(scores(after)).containsExactly("ann C 5.00 VERIFIED",
        "ann D NULL INSUFFICIENT", "bob C NULL INSUFFICIENT");
    assertThat(db.jdbc.sql("SELECT d.username || ' ' || TO_CHAR(c.contribution_value) FROM competency_contribution c "
        + "JOIN observation_competency_map m ON m.id = c.map_id "
        + "JOIN technical_observation o ON o.id = m.observation_id "
        + "JOIN developer d ON d.id = c.developer_id WHERE o.claim_type = 'SONAR_SECURITY_FIX'").query(String.class)
        .list()).containsExactly("ann 2.000");
    long maps = db.count("observation_competency_map");
    assertThat(evidence.observe()).isZero();
    long again = score(TestRuns.scoped(db.jdbc, 3));
    assertThat(scores(again)).isEqualTo(scores(after));
    assertThat(db.count("observation_competency_map")).isEqualTo(maps);
    assertThat(db.count("technical_observation")).isEqualTo(4);
  }

  @Test
  void aSonarProjectLinkedOutsideTheRunScopeIsExcluded() {
    SonarFixture sonar = new SonarFixture(db.jdbc, db.project2, "sq");
    sonar.mergeRequest(mr("merged", SHA, null, SHA), db.ann);
    sonar.analysis("A1", ScoringDb.EVENT_TIME, SHA);
    sonar.revision(fixed("I1", "VULNERABILITY", "bob@x", ScoringDb.EVENT_TIME), ScoringDb.EVENT_TIME);
    evidence.observe();
    long outside = TestRuns.scoped(db.jdbc, 1);
    db.jdbc.sql("DELETE FROM run_scope_project WHERE run_id = ? AND project_id = ?").params(outside, db.project2)
        .update();
    assertThat(scores(score(outside))).isEmpty();
    // in scope it is scored: one strong verified fix at the MR author's GitLab confidence
    assertThat(scores(score(TestRuns.scoped(db.jdbc, 2)))).containsExactly("ann C 2.50 VERIFIED");
  }
}
