package com.smg.report;

import static com.smg.audit.AuditService.Category.EXPORT;

import com.smg.audit.AuditService;
import com.smg.audit.AuditService.Outcome;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Governed exports (PR-F039, DRD 216/223). A request is checked and queued; {@link #drain} renders it off the request
 * thread. Only whitelisted result fields exist, so raw code and evidence text can never be exported. The file is
 * temporary: cleared on download or after {@code smg.reports.file-ttl}. Every denial and every outcome is written to
 * export_audit (insert-only, kept indefinitely) and mirrored to the shared audit log.
 */
@Service
class ExportService {
  enum Format {
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"), PDF("application/pdf");

    final String mediaType;

    Format(String mediaType) {
      this.mediaType = mediaType;
    }
  }

  enum Field {
    DEVELOPER("Developer"), USERNAME("Username"), COMPETENCY("Competency"), EVIDENCE_STATE("Evidence state"),
    PROFICIENCY("Proficiency (0-10)"), ECI("ECI"), AS_OF("As of (UTC)"), STATUS("Status"), METHODOLOGY("Methodology"),
    SCOPE("Scope");

    final String label;

    Field(String label) {
      this.label = label;
    }
  }

  /** No snapshot ids: the current canonical profile. The team and developer filters apply to either source. */
  record Request(@NotNull Format format, @NotEmpty @Size(max = 10) List<@NotNull Field> fields, @NotNull Boolean mask,
      @Size(max = 50) List<@NotNull @Positive Long> snapshotIds, @Positive Long teamId, @Positive Long developerId) {
    Request {
      snapshotIds = snapshotIds == null ? List.of() : snapshotIds;
    }
  }

  record Job(long id, String format, String status, String error, Request request, OffsetDateTime createdAt,
      OffsetDateTime finishedAt, OffsetDateTime expiresAt) {
  }

  record Download(Format format, byte[] content) {
  }

  record Queued(long id, String requester, String format, String requestJson) {
  }

  /** {@code windowFrom} (null: all history) and {@code sourceCutoff} are the period of the run behind the result. */
  private record Row(long developerId, String developer, String username, String competency, String evidenceState,
      BigDecimal proficiency, BigDecimal eci, LocalDateTime asOf, long methodologyId, String methodology,
      String publicationState, String scopeKey, OffsetDateTime windowFrom, OffsetDateTime sourceCutoff) {
  }

  /** The FROM and WHERE of the requested results, with their parameters. */
  private record Selection(String from, Map<String, Object> params) {
  }

  /** Reading results needs VIEW_ASSESSMENTS as well: an export never shows more than the requester can read. */
  static final Set<String> REQUIRED = Set.of("EXPORT_REPORTS", "VIEW_ASSESSMENTS");
  /** PR-F059 / DRD 19: observation-bias and permissible-use warning carried by every export. */
  static final String ADVISORY = "Advisory only: evidence-based, not a full measure of performance; no score means "
      + "incomplete coverage, not low proficiency; not for sole use in adverse employment decisions.";

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String JOB_COLUMNS = "SELECT id, format, status, error, request_json, created_at, finished_at, "
      + "expires_at FROM export_job WHERE requester = ?";

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final Clock clock;
  private final Duration ttl;
  private final int maxRows;

  @Autowired
  ExportService(JdbcClient jdbc, AuditService audit, Clock clock,
      @Value("${smg.reports.file-ttl:PT1H}") Duration ttl, @Value("${smg.reports.max-rows:20000}") int maxRows) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
    this.ttl = ttl;
    this.maxRows = maxRows;
  }

  /** Queues the export and returns its job id. A missing permission is audited, then refused (403). */
  long request(Request r, String user, Set<String> authorities) {
    String filter = JSON.writeValueAsString(r);
    if (!authorities.containsAll(REQUIRED)) {
      audit(null, user, false, filter, null, r.format(), Outcome.DENIED);
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied");
    }
    r.snapshotIds().forEach(id -> exists("assessment_snapshot", id));
    if (r.teamId() != null) {
      exists("team", r.teamId());
    }
    if (r.developerId() != null) {
      exists("developer", r.developerId());
    }
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO export_job (requester, format, request_json) VALUES (?, ?, ?)")
        .params(user, r.format().name(), filter).update(key, "id");
    return key.getKey().longValue();
  }

  /** The requester's 50 newest exports. */
  List<Job> list(String user) {
    return jdbc.sql(JOB_COLUMNS + " ORDER BY id DESC FETCH FIRST 50 ROWS ONLY").param(user).query(this::job).list();
  }

  Job job(long id, String user) {
    return jdbc.sql(JOB_COLUMNS + " AND id = ?").params(user, id).query(this::job).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown export"));
  }

  /** The file, once: only the request that wins the READY -> DOWNLOADED change gets it. Only the requester can. */
  Download download(long id, String user) {
    ResponseStatusException none = new ResponseStatusException(HttpStatus.NOT_FOUND, "No file to download");
    Download d = jdbc.sql("SELECT format, content FROM export_job WHERE id = ? AND requester = ? AND status = 'READY'")
        .params(id, user).query((rs, n) -> new Download(Format.valueOf(rs.getString(1)), rs.getBytes(2))).optional()
        .orElseThrow(() -> none);
    if (jdbc.sql("UPDATE export_job SET content = NULL, status = 'DOWNLOADED' WHERE id = ? AND status = 'READY'")
        .param(id).update() == 0) {
      throw none;
    }
    audit.record(EXPORT, "REPORT_DOWNLOADED", Outcome.SUCCESS, user, "EXPORT_JOB", String.valueOf(id), null);
    return d;
  }

  /** Expires unfetched files, then renders queued exports. {@code drain-cron} "-" disables the trigger (tests). */
  @Scheduled(cron = "${smg.reports.drain-cron:*/2 * * * * *}")
  public void drain() {
    jdbc.sql("UPDATE export_job SET content = NULL, status = 'EXPIRED' WHERE status = 'READY' AND expires_at < ?")
        .param(OffsetDateTime.now(clock)).update();
    jdbc.sql("SELECT id, requester, format, request_json FROM export_job WHERE status = 'QUEUED' ORDER BY id "
        + "FETCH FIRST 10 ROWS ONLY").query(Queued.class).list().forEach(this::generate);
  }

  /**
   * Compare-and-set on QUEUED: with several pods only the first finisher stores and audits. Any failure, including an
   * unreadable request, marks the job FAILED, so it never blocks the queue. The requester's rights are checked again.
   */
  void generate(Queued q) {
    OffsetDateTime now = OffsetDateTime.now(clock);
    boolean granted = entitled(q.requester());
    Request r = null;
    List<Row> rows = List.of();
    byte[] file = null;
    String error = null;
    try {
      if (!granted) {
        throw new IllegalStateException("Access denied: the requester can no longer export or view results");
      }
      r = JSON.readValue(q.requestJson(), Request.class);
      Selection sel = selection(r);
      rows = rows(sel);
      if (rows.size() > maxRows) {
        throw new IllegalStateException("More than " + maxRows + " results: narrow the scope");
      }
      List<String[]> lines = lines(q, r, rows, models(sel), now);
      file = r.format() == Format.PDF ? ReportFiles.pdf(lines) : ReportFiles.xlsx(lines);
    } catch (IOException | RuntimeException e) {
      error = e.getMessage();
    }
    boolean ok = file != null;
    if (jdbc.sql("UPDATE export_job SET status = ?, error = ?, content = ?, finished_at = ?, expires_at = ? "
            + "WHERE id = ? AND status = 'QUEUED'")
        .params(ok ? "READY" : "FAILED", cut(error, 400), file, now, ok ? now.plus(ttl) : null, q.id()).update() == 1) {
      audit(q.id(), q.requester(), granted, q.requestJson(),
          r == null ? null : source(r) + "; methodology " + methodologies(rows), Format.valueOf(q.format()),
          !granted ? Outcome.DENIED : ok ? Outcome.SUCCESS : Outcome.FAILURE);
    }
  }

  /** Still an ACTIVE user holding both rights (a role may have been revoked since the request). */
  private boolean entitled(String user) {
    return jdbc.sql("SELECT COUNT(DISTINCT p.code) FROM app_user u JOIN app_user_role ur ON ur.user_id = u.id "
        + "JOIN app_role_permission rp ON rp.role_id = ur.role_id JOIN app_permission p ON p.id = rp.permission_id "
        + "WHERE u.username = :u AND u.status = 'ACTIVE' AND p.code IN (:codes)").param("u", user)
        .param("codes", REQUIRED).query(Long.class).single() == REQUIRED.size();
  }

  private static String source(Request r) {
    return r.snapshotIds().isEmpty() ? "current profile" : "snapshots " + r.snapshotIds();
  }

  private List<String[]> lines(Queued q, Request r, List<Row> rows, List<String> models, OffsetDateTime now) {
    List<String[]> lines = new ArrayList<>();
    for (String meta : List.of("Skill Matrix export #" + q.id(), "Methodology: " + methodologies(rows),
        "Scope: " + source(r) + " (scope keys: " + distinct(rows.stream().map(Row::scopeKey)) + ")",
        "Period and source cutoff (UTC): " + distinct(rows.stream().map(ExportService::period)),
        "AI model versions: " + (models.isEmpty() ? "none recorded" : String.join("; ", models)),
        "Status: " + String.join("; ", rows.stream().map(x -> status(x.publicationState())).distinct().toList()),
        "Generated (UTC): " + now, "Requested by: " + q.requester(),
        "Masking: " + (r.mask() ? "names and identities replaced by per-export pseudonyms" : "off"),
        "Raw code and evidence text: excluded", "Results: " + rows.size(), ADVISORY)) {
      lines.add(new String[] {meta});
    }
    lines.add(r.fields().stream().map(f -> f.label).toArray(String[]::new));
    Map<Long, String> alias = new HashMap<>();
    for (Row row : rows) {
      Row v = r.mask() ? masked(row, alias.computeIfAbsent(row.developerId(), k -> "Developer " + (alias.size() + 1)))
          : row;
      lines.add(r.fields().stream().map(f -> value(f, v)).toArray(String[]::new));
    }
    return lines;
  }

  private static Row masked(Row r, String alias) {
    return new Row(r.developerId(), alias, alias, r.competency(), r.evidenceState(), r.proficiency(), r.eci(),
        r.asOf(), r.methodologyId(), r.methodology(), r.publicationState(), r.scopeKey(), r.windowFrom(),
        r.sourceCutoff());
  }

  private static String value(Field f, Row r) {
    return switch (f) {
      case DEVELOPER -> r.developer();
      case USERNAME -> r.username();
      case COMPETENCY -> r.competency();
      case EVIDENCE_STATE -> r.evidenceState();
      case PROFICIENCY -> Objects.toString(r.proficiency(), "No score");
      case ECI -> Objects.toString(r.eci(), "n/a");
      case AS_OF -> r.asOf().toString();
      case STATUS -> status(r.publicationState());
      case METHODOLOGY -> methodology(r);
      case SCOPE -> r.scopeKey();
    };
  }

  private static String status(String publicationState) {
    return publicationState.equals("FINALIZED") ? "Published" : "Provisional: assessment incomplete";
  }

  private static String methodology(Row r) {
    return r.methodology() + " (version id " + r.methodologyId() + ")";
  }

  private static String methodologies(List<Row> rows) {
    return distinct(rows.stream().map(ExportService::methodology));
  }

  private static String period(Row r) {
    return (r.windowFrom() == null ? "all history" : r.windowFrom().toString()) + " to " + r.sourceCutoff();
  }

  private static String distinct(java.util.stream.Stream<String> values) {
    return String.join("; ", values.distinct().toList());
  }

  private Selection selection(Request r) {
    boolean snapshots = !r.snapshotIds().isEmpty();
    StringBuilder sql = new StringBuilder(" FROM ").append(snapshots
            ? "snapshot_result x JOIN assessment_snapshot a ON a.id = x.snapshot_id JOIN assessment_run r ON r.id = a.run_id"
            : "canonical_current_profile x JOIN canonical_profile_config g ON g.id = x.config_id AND g.status = 'ACTIVE' "
                + "JOIN assessment_run r ON r.id = x.run_id")
        .append(" JOIN competency_score s ON s.id = x.score_id JOIN developer d ON d.id = s.developer_id "
            + "JOIN competency c ON c.id = s.competency_id JOIN methodology_version m ON m.id = s.methodology_version_id "
            + "WHERE 1 = 1");
    Map<String, Object> params = new HashMap<>();
    if (snapshots) {
      sql.append(" AND x.snapshot_id IN (:snapshots)");
      params.put("snapshots", r.snapshotIds());
    }
    if (r.developerId() != null) {
      sql.append(" AND s.developer_id = :developer");
      params.put("developer", r.developerId());
    }
    // shortcut: current team membership, also for older snapshots; use the snapshot's cutoff if HR asks for it.
    if (r.teamId() != null) {
      sql.append(" AND s.developer_id IN (SELECT developer_id FROM team_member WHERE team_id = :team "
          + "AND valid_from <= CURRENT_DATE AND (valid_to IS NULL OR valid_to > CURRENT_DATE))");
      params.put("team", r.teamId());
    }
    return new Selection(sql.toString(), params);
  }

  /** At most maxRows + 1 rows: one more than allowed is enough to refuse. */
  private List<Row> rows(Selection sel) {
    Map<String, Object> params = new HashMap<>(sel.params());
    params.put("limit", maxRows + 1);
    return jdbc.sql("SELECT d.id, d.display_name, d.username, c.code, s.evidence_state, s.proficiency, s.eci, s.as_of, "
            + "m.id, m.name, r.publication_state, s.scope_key, r.window_from, r.source_cutoff" + sel.from()
            + " ORDER BY d.id, c.code, s.id FETCH FIRST :limit ROWS ONLY").params(params)
        .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
            rs.getBigDecimal(6), rs.getBigDecimal(7), rs.getObject(8, LocalDateTime.class), rs.getLong(9),
            rs.getString(10), rs.getString(11), rs.getString(12), rs.getObject(13, OffsetDateTime.class),
            rs.getObject(14, OffsetDateTime.class)))
        .list();
  }

  /**
   * The AI model and prompt versions behind the exported results' validated observations.
   * shortcut: contributions are keyed by developer, competency and methodology, not by as-of, so a model used only
   * after a result's cutoff is listed too; link scores to observations if exact per-result provenance is needed.
   */
  private List<String> models(Selection sel) {
    return jdbc.sql("SELECT DISTINCT v.model_identifier || ' (prompt ' || v.prompt_version || ')' FROM "
            + "model_config_version v WHERE v.id IN (SELECT o.model_config_id FROM technical_observation o "
            + "JOIN observation_competency_map om ON om.observation_id = o.id JOIN competency_contribution cc "
            + "ON cc.map_id = om.id WHERE EXISTS (SELECT 1" + sel.from() + " AND cc.developer_id = s.developer_id "
            + "AND cc.competency_id = s.competency_id AND cc.methodology_version_id = s.methodology_version_id)) "
            + "ORDER BY 1").params(sel.params()).query(String.class).list();
  }

  private Job job(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
    return new Job(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
        JSON.readValue(rs.getString(5), Request.class), rs.getObject(6, OffsetDateTime.class),
        rs.getObject(7, OffsetDateTime.class), rs.getObject(8, OffsetDateTime.class));
  }

  private void exists(String table, long id) {
    if (jdbc.sql("SELECT COUNT(*) FROM " + table + " WHERE id = ?").param(id).query(Long.class).single() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown " + table.replace('_', ' ') + " " + id);
    }
  }

  private void audit(Long job, String user, boolean granted, String filter, String assessment, Format format,
      Outcome outcome) {
    jdbc.sql("INSERT INTO export_audit (job_id, requester, permission, filter_json, assessment, format, outcome) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)")
        .params(job, user, granted ? "GRANTED" : "DENIED", filter,
            cut(assessment, 1000), format.name(),
            outcome.name())
        .update();
    audit.record(EXPORT, "REPORT_EXPORT", outcome, user, "EXPORT_JOB", Objects.toString(job, null), assessment);
  }

  private static String cut(String s, int max) {
    return s == null ? null : s.substring(0, Math.min(max, s.length()));
  }
}
