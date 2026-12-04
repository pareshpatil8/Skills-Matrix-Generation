package com.smg.evidence;

import static com.smg.audit.AuditService.Category.JOB_CONTROL;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import com.smg.evidence.CapacityBenchmark.BenchmarkReport;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** PR-F051: an AI administrator queues a capacity benchmark and reads the reports (newest first, last 20). */
@RestController
@RequestMapping("/api/v1/ai/capacity-benchmarks")
class CapacityBenchmarkController {
  record BenchmarkRequest(@Min(1) @Max(1000) int sampleSize) {}

  /** report is null until the run succeeded; error holds the reason of a failed run. */
  record BenchmarkRun(long taskId, String state, String error, BenchmarkReport report, OffsetDateTime createdAt) {}

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final Optional<CapacityBenchmark> benchmark;

  CapacityBenchmarkController(JdbcClient jdbc, AuditService audit, Optional<CapacityBenchmark> benchmark) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.benchmark = benchmark;
  }

  @PostMapping
  @PreAuthorize("hasAuthority('MANAGE_AI_CONFIG')")
  ResponseEntity<Map<String, Long>> start(@Valid @RequestBody BenchmarkRequest body, Authentication auth) {
    long id = benchmark.orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
        "The primary Qwen is not configured")).submit(body.sampleSize());
    audit.record(JOB_CONTROL, "CAPACITY_BENCHMARK_QUEUED", SUCCESS, auth.getName(), "ANALYSIS_TASK",
        String.valueOf(id), "sample size " + body.sampleSize());
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("taskId", id));
  }

  @GetMapping
  @PreAuthorize("hasAuthority('MANAGE_AI_CONFIG')")
  List<BenchmarkRun> runs() {
    return jdbc.sql("SELECT id, state, last_error, result_json, created_at FROM analysis_task WHERE task_type = ? "
        + "ORDER BY id DESC FETCH FIRST 20 ROWS ONLY").param(CapacityBenchmark.TASK_TYPE)
        .query((rs, n) -> new BenchmarkRun(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4) == null ? null
            : CapacityBenchmark.JSON.readValue(rs.getString(4), BenchmarkReport.class),
            rs.getObject(5, OffsetDateTime.class)))
        .list();
  }
}
