package com.smg.evidence;

import static com.smg.audit.AuditService.Category.JOB_CONTROL;
import static com.smg.audit.AuditService.Outcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.smg.audit.AuditService;
import com.smg.evidence.CapacityBenchmark.Population;
import com.smg.evidence.CapacityBenchmark.BenchmarkReport;
import com.smg.evidence.CapacityBenchmarkController.BenchmarkRequest;
import com.smg.evidence.CapacityBenchmarkController.BenchmarkRun;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

/** PR-F051 admin API: queue (audited), refuse without a primary, list runs with their reports. */
class CapacityBenchmarkControllerTest {
  final EvidenceDb db = new EvidenceDb();
  final AuditService audit = mock(AuditService.class);
  final CapacityBenchmark benchmark = mock(CapacityBenchmark.class);
  final TestingAuthenticationToken admin = new TestingAuthenticationToken("ada", "x");

  @AfterEach
  void close() {
    db.close();
  }

  @Test
  void queuesAnAuditedBenchmark() {
    when(benchmark.submit(25)).thenReturn(42L);
    var response = new CapacityBenchmarkController(db.jdbc, audit, Optional.of(benchmark)).start(new BenchmarkRequest(25), admin);
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    assertThat(response.getBody()).isEqualTo(Map.of("taskId", 42L));
    verify(audit).record(JOB_CONTROL, "CAPACITY_BENCHMARK_QUEUED", SUCCESS, "ada", "ANALYSIS_TASK", "42",
        "sample size 25");
  }

  @Test
  void refusesWithoutAConfiguredPrimary() {
    assertThatThrownBy(() -> new CapacityBenchmarkController(db.jdbc, audit, Optional.empty()).start(new BenchmarkRequest(1), admin))
        .isInstanceOfSatisfying(ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    verifyNoInteractions(audit);
  }

  @Test
  void listsRunsNewestFirstWithTheirReports() {
    BenchmarkReport report = new BenchmarkReport("x1", 3, 2, new Population(1, 2, 1, 0.5), 1, 1, 0, Map.of(), 1, 0, null, 5, 6, 7, 0.1);
    long done = db.insert("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts, "
        + "result_json) VALUES ('capacity-benchmark:1:a', 'CAPACITY_BENCHMARK', 'SUCCEEDED', 3, ?)",
        CapacityBenchmark.JSON.writeValueAsString(report));
    long queued = db.insert("INSERT INTO analysis_task (compatibility_fingerprint, task_type, state, max_attempts) "
        + "VALUES ('capacity-benchmark:1:b', 'CAPACITY_BENCHMARK', 'READY', 3)");
    List<BenchmarkRun> runs = new CapacityBenchmarkController(db.jdbc, audit, Optional.empty()).runs();
    assertThat(runs).extracting(BenchmarkRun::taskId, BenchmarkRun::state, BenchmarkRun::report)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(queued, "READY", null),
            org.assertj.core.groups.Tuple.tuple(done, "SUCCEEDED", report));
    assertThat(runs.get(0).createdAt()).isNotNull();
  }
}
