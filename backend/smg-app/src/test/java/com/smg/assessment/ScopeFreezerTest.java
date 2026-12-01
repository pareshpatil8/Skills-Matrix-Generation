package com.smg.assessment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.smg.assessment.RunService.RunType;
import com.smg.audit.AuditService;
import com.smg.extract.ExtractionTask;
import com.smg.identity.AttributionTask;
import com.smg.ingest.gitlab.GitLabCollector;
import com.smg.ingest.gitlab.GitLabDiscovery;
import com.smg.ingest.sonar.SonarCollectTask;
import com.smg.scoring.ScoringTask;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** AT-02, AT-03: a dynamic developer scope freezes the run's in-scope contributors once, after attribution. */
class ScopeFreezerTest {
  static final OffsetDateTime NOW = RunServiceTest.NOW;
  static final OffsetDateTime FROM = OffsetDateTime.parse("2026-01-01T00:00:00Z");

  final AssessmentDb db = new AssessmentDb();
  final GitLabCollector collector = mock(GitLabCollector.class);
  final AttributionTask attribution = mock(AttributionTask.class);
  final ExtractionTask extraction = mock(ExtractionTask.class);
  final Clock clock = Clock.fixed(NOW.toInstant(), ZoneOffset.UTC);
  final RunService runs = new RunService(db.jdbc, db.txm, mock(AuditService.class), collector,
      mock(GitLabDiscovery.class), mock(SonarCollectTask.class), attribution,
      extraction, mock(ScoringTask.class), clock);
  final ScopeFreezer freezer = new ScopeFreezer(db.jdbc, db.txm, Clock.offset(clock, java.time.Duration.ofHours(1)));

  {
    when(collector.submit(anyLong(), anyLong(), any(), any())).thenReturn(1L);
    when(attribution.submit(anyLong(), anySet())).thenReturn(2L);
  }

  @AfterEach
  void close() {
    db.close();
  }

  long start(Set<Long> developers, Set<Long> excluded) {
    return runs.start(RunType.BASELINE, null,
        new Selectors(null, Set.of(db.ga, db.gb), developers, null, excluded, null, FROM, null, null), "op");
  }

  OffsetDateTime frozenAt(long run) {
    return db.jdbc.sql("SELECT members_frozen_at FROM assessment_run WHERE id = ?").param(run)
        .query(OffsetDateTime.class).single();
  }

  @Test
  void contributorsOfTheFrozenProjectsInsideTheWindowBecomeMembersOnce() {
    long run = start(Set.of(), Set.of(db.bob));
    long carl = db.developer(21, "carl");
    long dora = db.developer(22, "dora");
    long eve = db.developer(23, "eve");
    long finn = db.developer(24, "finn");
    db.contribution(db.ga, carl, FROM); // window start is inclusive
    db.contribution(db.gb, db.merged, FROM.plusDays(1)); // a merged duplicate counts for its canonical developer
    db.contribution(db.gb, finn, RunServiceTest.CUTOFF); // so is the cutoff
    db.contribution(db.ga, db.bob, FROM.plusDays(2)); // excluded
    db.contribution(db.ga, dora, FROM.minusSeconds(1)); // before the window
    db.contribution(db.ga, dora, RunServiceTest.CUTOFF.plusSeconds(1)); // after the cutoff
    db.contribution(db.gxc, eve, FROM.plusDays(3)); // project outside the scope
    freezer.freezeContributors(run);
    assertThat(db.members("run_scope_developer", run)).containsExactly(db.ann + ":CONTRIBUTOR_IN_SCOPE",
        carl + ":CONTRIBUTOR_IN_SCOPE", finn + ":CONTRIBUTOR_IN_SCOPE");
    OffsetDateTime frozen = NOW.plusHours(1);
    assertThat(frozenAt(run)).isEqualTo(frozen);
    assertThat(db.count("SELECT COUNT(*) FROM run_scope_developer WHERE run_id = ? AND resolved_at = ?", run, frozen))
        .isEqualTo(3);

    db.contribution(db.gb, eve, FROM.plusDays(4)); // appears after the freeze
    freezer.freezeContributors(run);
    assertThat(db.members("run_scope_developer", run)).hasSize(3);
    assertThat(frozenAt(run)).isEqualTo(frozen);
  }

  @Test
  void namedDevelopersAreFinalAtStartAndNotTouchedLater() {
    long run = start(Set.of(db.bob), Set.of());
    db.contribution(db.ga, db.ann, FROM.plusDays(1));
    freezer.freezeContributors(run);
    assertThat(db.members("run_scope_developer", run)).containsExactly(db.bob + ":SELECTED");
    assertThat(frozenAt(run)).isEqualTo(NOW);
  }

  @Test
  void aDynamicScopeWithoutContributorsIsFrozenEmpty() {
    long run = start(Set.of(), Set.of());
    freezer.freezeContributors(run);
    assertThat(db.members("run_scope_developer", run)).isEmpty();
    assertThat(frozenAt(run)).isNotNull();
  }
}
