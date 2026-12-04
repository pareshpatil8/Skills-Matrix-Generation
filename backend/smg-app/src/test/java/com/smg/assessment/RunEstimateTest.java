package com.smg.assessment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.assessment.RunEstimate.Estimate;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** UI-09: the expected-work estimate resolves the scope like a launch, reads only, and counts reuse. */
class RunEstimateTest {
  static final OffsetDateTime NOW = OffsetDateTime.of(2026, 6, 15, 10, 30, 0, 0, ZoneOffset.UTC);
  static final OffsetDateTime OLD = NOW.minusMonths(30);
  static final OffsetDateTime RECENT = NOW.minusMonths(1);

  final AssessmentDb db = new AssessmentDb();
  final RunEstimate estimate = new RunEstimate(db.jdbc, Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));
  int seq;

  @AfterEach
  void close() {
    db.close();
  }

  static Selectors all() {
    return new Selectors(null, null, null, null, null, null, null, null, null);
  }

  static Selectors projects(Set<Long> projects, Set<Long> developers, Integer months) {
    return new Selectors(null, projects, developers, null, null, months, null, null, null);
  }

  /** Latest version of a new object in {@code project} at {@code at}; returns its version id. */
  long version(long project, OffsetDateTime at) {
    db.contribution(project, db.ann, at);
    return db.count("SELECT MAX(id) FROM source_object_version");
  }

  /** An extraction part of {@code version}; the part is numbered so that several fit one version. */
  long part(long version, String extractor, String decision) {
    int n = ++seq;
    return db.insert("INSERT INTO extraction_result (object_version_id, extractor_version, part_no, part_count, "
        + "decision, skip_reasons, est_prompt_tokens, input_fingerprint, facts_json) VALUES (?, ?, ?, 99, ?, ?, ?, ?, '{}')",
        version, extractor, n, decision, decision.equals("SKIP") ? "X" : null, decision.equals("AI_ELIGIBLE") ? 5 : 0,
        String.format("%064d", n));
  }

  void analysed(long part, String type, String state) {
    db.insert("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) "
        + "VALUES (?, ?, ?, 3)", "analyze:" + part + ":7:v1", type, state);
  }

  @Test
  void countsCollectedVersionsAiPartsAndWhatEarlierAnalysisCovers() {
    long v1 = version(db.ga, RECENT);
    long v2 = version(db.ga, RECENT);
    long v3 = version(db.gb, RECENT);
    version(db.gxc, RECENT); // outside the scope below
    long done = part(v1, "x1", "AI_ELIGIBLE");
    part(v1, "x1", "AI_ELIGIBLE");
    part(v2, "x1", "DETERMINISTIC_ONLY");
    long wrongType = part(v3, "x1", "AI_ELIGIBLE");
    long notDone = part(v3, "x1", "AI_ELIGIBLE");
    part(v3, "x0", "AI_ELIGIBLE"); // an older extractor version is not counted
    part(v3, "x1", "SKIP");
    analysed(done, "ANALYZE", "SUCCEEDED");
    analysed(wrongType, "SCORE", "SUCCEEDED");
    analysed(notDone, "ANALYZE", "FAILED_TERMINAL");

    assertThat(estimate.of(null, projects(Set.of(db.ga, db.gb), Set.of(), null)))
        .isEqualTo(new Estimate(2, null, 3, 4, 1, 3));
  }

  @Test
  void aWindowBoundsTheCountsAndNamedDevelopersAreCounted() {
    version(db.ga, OLD);
    long recent = version(db.ga, RECENT);
    part(recent, "x1", "AI_ELIGIBLE");
    part(db.count("SELECT MIN(id) FROM source_object_version"), "x1", "AI_ELIGIBLE");

    assertThat(estimate.of(null, projects(Set.of(db.ga), Set.of(db.ann, db.bob), 12)))
        .isEqualTo(new Estimate(1, 2, 1, 1, 0, 1));
    assertThat(estimate.of(null, projects(Set.of(db.ga), Set.of(), null)))
        .isEqualTo(new Estimate(1, null, 2, 2, 0, 2));
  }

  @Test
  void aSavedProfileIsEstimatedFromItsCurrentVersionAndAnEmptyBaseIsZero() {
    ProfileService profiles = new ProfileService(db.jdbc, db.txm, org.mockito.Mockito.mock(com.smg.audit.AuditService.class));
    long profile = profiles.create("p", projects(Set.of(db.gb), Set.of(), 6), "op").profileId();
    assertThat(estimate.of(profile, null)).isEqualTo(new Estimate(1, null, 0, 0, 0, 0));
    assertThat(estimate.of(null, all()).projects()).isEqualTo(3);
  }

  @Test
  void theSameScopeErrorsAsALaunch() {
    assertThatThrownBy(() -> estimate.of(null, null)).isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThatThrownBy(() -> estimate.of(9999L, null)).isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThatThrownBy(() -> estimate.of(null, projects(Set.of(db.old), Set.of(), null)))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(() -> estimate.of(null, new Selectors(null, null, null, null, null, null,
        NOW.plusDays(1).minusYears(1), NOW.plusDays(1), null))).hasMessageContaining("future");
  }
}
