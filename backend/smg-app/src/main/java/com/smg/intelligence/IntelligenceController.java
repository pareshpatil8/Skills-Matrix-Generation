package com.smg.intelligence;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Team and staffing intelligence over the ACTIVE canonical profile (PR-F033..F035, DRD §9.2, §9.3), as of today's team
 * membership and roles. Each read is a fixed number of set-based queries (no N+1). Nothing here ranks or averages
 * results of different methodologies or scopes, and INSUFFICIENT or missing evidence is an unknown, never a gap.
 */
@RestController
@EnableConfigurationProperties(IntelligenceProperties.class)
@RequestMapping("/api/v1")
@PreAuthorize("hasAuthority('VIEW_ASSESSMENTS')")
class IntelligenceController {
  private static final String TEAM = "d.id IN (SELECT developer_id FROM team_member WHERE team_id = :t "
      + "AND valid_from <= :d AND (valid_to IS NULL OR valid_to > :d))";
  private static final String CELLS = "SELECT d.username, d.display_name, x.developer_id, x.competency_id, c.code, "
      + "s.id AS score_id, s.proficiency, s.eci, s.evidence_state, s.methodology_version_id, s.scope_key, s.as_of "
      + "FROM canonical_current_profile x JOIN canonical_profile_config g ON g.id = x.config_id "
      + "JOIN competency_score s ON s.id = x.score_id JOIN competency c ON c.id = x.competency_id "
      + "JOIN developer d ON d.id = x.developer_id WHERE g.status = 'ACTIVE' AND ";

  /** A scored canonical result of developer d in a requested competency (append a further condition). */
  private static final String SCORED = "SELECT 1 FROM canonical_current_profile x JOIN canonical_profile_config g "
      + "ON g.id = x.config_id JOIN competency_score s ON s.id = x.score_id WHERE g.status = 'ACTIVE' "
      + "AND x.developer_id = d.id AND x.competency_id IN (:ids) AND s.proficiency IS NOT NULL ";

  record Page<T>(List<T> items, long total, int page, int size) {}

  /** A developer's canonical result for one competency; MISSING (all nulls) when there is none. */
  record Cell(long competencyId, Long scoreId, BigDecimal proficiency, BigDecimal eci, String evidenceState,
      boolean lowEci, Long methodologyId, String scopeKey, OffsetDateTime asOf) {}

  /**
   * Per competency: denominator (current members), scored, missing (INSUFFICIENT or no result) and the low-ECI cohort,
   * kept apart. {@code mean} is null when nothing is scored or the scores mix methodologies or scopes.
   */
  record Column(long competencyId, String code, String name, int denominator, int scored, int missingEvidence,
      int lowEci, boolean mixed, BigDecimal mean) {}

  record Row(long developerId, String username, String displayName, String roleCode, List<Cell> cells) {}

  record Heatmap(long teamId, LocalDate asOf, BigDecimal lowEciThreshold, List<Column> competencies,
      Page<Row> developers) {}

  /** {@code status}: MET, GAP or UNKNOWN (no number without sufficient evidence; DRD 198). */
  record Gap(long competencyId, String competency, int target, String status, BigDecimal gap, Cell result) {}

  record DeveloperGaps(long developerId, String username, String displayName, String roleCode, List<Gap> gaps) {}

  /**
   * One competency's evidence-backed need: {@code below} members under target by {@code meanGap} on average;
   * {@code priority} = meanGap x below; both are null when the results mix methodologies or scopes (then unranked).
   */
  record Priority(long competencyId, String competency, int targeted, int below, int unknown, BigDecimal meanGap,
      BigDecimal priority, boolean mixed) {}

  record RoleGaps(LocalDate asOf, BigDecimal lowEciThreshold, Page<DeveloperGaps> developers,
      List<Priority> priorities, List<Priority> unknowns) {}

  /** A low-ECI result ({@code result.lowEci}) means "verify before high-impact assignment", never exclusion (§9.2). */
  record Match(String competency, Cell result) {}

  /**
   * Candidates with the low-ECI threshold their flags were computed with. {@code unknownEvidence}: developers who are
   * not candidates but lack a scored result for a requested competency (unknown, not disqualified; DRD 213).
   */
  record Staffing(BigDecimal lowEciThreshold, Page<Candidate> candidates, long unknownEvidence) {}

  record Candidate(long developerId, String username, String displayName, int requested, List<Match> matches) {}

  record Competency(long id, String code, String name) {}

  /** Developer x role-target pairs by status as of today's roles: a count of pairs, not of developers. */
  record GapCounts(int met, int gap, int unknown) {}

  /** Canonical results of ACTIVE developers: scored, of which low ECI (verify, never exclude), and without a score. */
  record Confidence(int scored, int lowEci, int unscored) {}

  /** One canonical snapshot; counts are never compared across {@code methodologyId}s. */
  record TrendPoint(long snapshotId, OffsetDateTime finalizedAt, long methodologyId, int scored, int unscored,
      int lowEci) {}

  record Insights(BigDecimal lowEciThreshold, GapCounts gaps, Confidence confidence, List<TrendPoint> trend) {}

  private record Person(long id, String username, String displayName, String roleCode) {}

  private record Target(String roleCode, long competencyId, String code, int targetLevel) {}

  private final JdbcClient jdbc;
  private final Clock clock;
  private final BigDecimal lowEci;

  IntelligenceController(JdbcClient jdbc, Clock clock, IntelligenceProperties properties) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.lowEci = properties.lowEciThreshold();
  }

  /** Current members x competencies (the ACTIVE taxonomy's plus any the members have results for). */
  @GetMapping("/teams/{id}/heatmap")
  Heatmap heatmap(@PathVariable("id") long id,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    Map<String, Object> p = params(team(id));
    List<Person> people = people(TEAM, p);
    Map<Long, Map<Long, Cell>> cells = cells(TEAM, p);
    List<Column> columns = new ArrayList<>();
    jdbc.sql("SELECT id, code, name FROM competency WHERE taxonomy_version_id IN (SELECT id FROM taxonomy_version "
        + "WHERE status = 'ACTIVE') OR id IN (SELECT competency_id FROM canonical_current_profile WHERE developer_id IN "
        + "(SELECT d.id FROM developer d WHERE " + TEAM + ")) ORDER BY code, id").params(p).query(rs -> {
          long c = rs.getLong(1);
          List<Cell> column = people.stream().map(m -> cell(cells, m.id(), c)).toList();
          List<Cell> scored = column.stream().filter(x -> x.proficiency() != null).toList();
          boolean mixed = mixed(scored);
          columns.add(new Column(c, rs.getString(2), rs.getString(3), column.size(), scored.size(),
              column.size() - scored.size(), (int) scored.stream().filter(Cell::lowEci).count(), mixed,
              mixed ? null : mean(scored.stream().map(Cell::proficiency).toList())));
        });
    List<Row> rows = people.stream().map(m -> new Row(m.id(), m.username(), m.displayName(), m.roleCode(),
        columns.stream().map(c -> cell(cells, m.id(), c.competencyId())).toList())).toList();
    return new Heatmap(id, today(), lowEci, columns, page(rows, page, size));
  }

  /** Target minus demonstrated score per competency of each developer's current role, with training priorities. */
  @GetMapping("/role-gaps")
  RoleGaps roleGaps(@RequestParam(name = "teamId", required = false) @Positive Long teamId,
      @RequestParam(name = "developerId", required = false) @Positive Long developerId,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    if ((teamId == null) == (developerId == null)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give exactly one of teamId and developerId");
    }
    String who = teamId == null ? "d.id = :t" : TEAM;
    Map<String, Object> p = params(teamId == null ? developer(developerId) : team(teamId));
    List<Person> people = people(who, p);
    Map<Long, Map<Long, Cell>> cells = cells(who, p);
    List<Target> targets = targets();
    List<DeveloperGaps> all = people.stream().map(m -> new DeveloperGaps(m.id(), m.username(), m.displayName(),
        m.roleCode(), targets.stream().filter(t -> t.roleCode().equals(m.roleCode()))
            .map(t -> gap(t, cell(cells, m.id(), t.competencyId()))).toList())).toList();
    Map<String, List<Gap>> byCompetency = new TreeMap<>();
    all.forEach(d -> d.gaps().forEach(g -> byCompetency.computeIfAbsent(g.competency(), k -> new ArrayList<>())
        .add(g)));
    List<Priority> priorities = byCompetency.values().stream().map(IntelligenceController::priority).toList();
    return new RoleGaps(today(), lowEci, page(all, page, size), priorities.stream().filter(x -> x.below() > 0)
        .sorted(Comparator.comparing(Priority::priority, Comparator.nullsLast(Comparator.reverseOrder()))).toList(),
        priorities.stream().filter(x -> x.unknown() > 0).toList());
  }

  /**
   * Developers with a result of at least {@code minLevel} in any requested competency, listed by name (not ranked:
   * results of different methodologies or scopes are not comparable). No one is excluded for a low ECI.
   */
  @GetMapping("/staffing-insights")
  Staffing staffing(@RequestParam("competencyIds") @NotEmpty @Size(max = 50) List<@Positive Long> competencyIds,
      @RequestParam(name = "minLevel", defaultValue = "0") @Min(0) @Max(10) int minLevel,
      @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(1_000_000) int page,
      @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(200) int size) {
    List<Long> ids = competencyIds.stream().distinct().toList();
    Map<Long, Candidate> candidates = new LinkedHashMap<>();
    jdbc.sql(CELLS + "x.competency_id IN (:ids) AND s.proficiency >= :min ORDER BY d.username, d.id, c.code")
        .param("ids", ids).param("min", minLevel).query(rs -> {
          Candidate c = new Candidate(rs.getLong("developer_id"), rs.getString("username"),
              rs.getString("display_name"), ids.size(), new ArrayList<>());
          candidates.putIfAbsent(c.developerId(), c);
          candidates.get(c.developerId()).matches().add(new Match(rs.getString("code"), cell(rs)));
        });
    long unknown = jdbc.sql("SELECT COUNT(*) FROM developer d WHERE d.status = 'ACTIVE' "
        + "AND NOT EXISTS (" + SCORED + "AND s.proficiency >= :min) AND (" + SCORED.replace("SELECT 1", "SELECT COUNT(*)")
        + ") < :n").param("ids", ids).param("min", minLevel).param("n", ids.size()).query(Long.class).single();
    return new Staffing(lowEci, page(List.copyOf(candidates.values()), page, size), unknown);
  }

  /**
   * Organisation-wide gaps, confidence and trend for the management overview (UI-02), from the same canonical results
   * and role targets as the team views; nothing is scored or averaged here. The trend is the last ten canonical
   * snapshots' result counts, oldest first.
   */
  @GetMapping("/overview/insights")
  Insights insights() {
    String everyone = "d.status = 'ACTIVE'";
    Map<String, Object> p = Map.of("d", today());
    List<Person> people = people(everyone, p);
    Map<Long, Map<Long, Cell>> cells = cells(everyone, p);
    List<Target> targets = targets();
    List<Gap> gaps = people.stream().flatMap(m -> targets.stream().filter(t -> t.roleCode().equals(m.roleCode()))
        .map(t -> gap(t, cell(cells, m.id(), t.competencyId())))).toList();
    List<Cell> results = cells.values().stream().flatMap(c -> c.values().stream()).toList();
    int scored = (int) results.stream().filter(c -> c.proficiency() != null).count();
    List<TrendPoint> trend = jdbc.sql("SELECT n.id, n.finalized_at, n.methodology_version_id, "
        + "COUNT(CASE WHEN s.proficiency IS NOT NULL THEN 1 END), COUNT(CASE WHEN s.id IS NOT NULL AND s.proficiency IS NULL THEN 1 END), "
        + "COUNT(CASE WHEN s.proficiency IS NOT NULL AND (s.eci IS NULL OR s.eci < :low) THEN 1 END) "
        + "FROM (SELECT id, finalized_at, methodology_version_id FROM assessment_snapshot WHERE canonical = 1 "
        + "ORDER BY finalized_at DESC, id DESC FETCH FIRST 10 ROWS ONLY) n "
        + "LEFT JOIN snapshot_result x ON x.snapshot_id = n.id LEFT JOIN competency_score s ON s.id = x.score_id "
        + "GROUP BY n.id, n.finalized_at, n.methodology_version_id ORDER BY n.finalized_at, n.id")
        .param("low", lowEci).query((rs, n) -> new TrendPoint(rs.getLong(1), rs.getObject(2, OffsetDateTime.class),
            rs.getLong(3), rs.getInt(4), rs.getInt(5), rs.getInt(6))).list();
    return new Insights(lowEci,
        new GapCounts(count(gaps, "MET"), count(gaps, "GAP"), count(gaps, "UNKNOWN")),
        new Confidence(scored, (int) results.stream().filter(Cell::lowEci).count(), results.size() - scored), trend);
  }

  private static int count(List<Gap> gaps, String status) {
    return (int) gaps.stream().filter(g -> g.status().equals(status)).count();
  }

  private List<Target> targets() {
    return jdbc.sql("SELECT r.role_code, r.competency_id, c.code, r.target_level FROM role_target r "
        + "JOIN taxonomy_version v ON v.id = r.taxonomy_version_id JOIN competency c ON c.id = r.competency_id "
        + "WHERE v.status = 'ACTIVE' ORDER BY c.code").query(Target.class).list();
  }

  /** The ACTIVE taxonomy's competencies (ids for the staffing query). */
  @GetMapping("/competencies")
  List<Competency> competencies() {
    return jdbc.sql("SELECT c.id, c.code, c.name FROM competency c JOIN taxonomy_version v "
        + "ON v.id = c.taxonomy_version_id WHERE v.status = 'ACTIVE' ORDER BY c.code").query(Competency.class).list();
  }

  private long team(long id) {
    if (jdbc.sql("SELECT COUNT(*) FROM team WHERE id = ?").param(id).query(Long.class).single() == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown team");
    }
    return id;
  }

  /** The canonical developer (a merged duplicate resolves to its canonical profile). */
  private long developer(long id) {
    return jdbc.sql("SELECT COALESCE(merged_into_id, id) FROM developer WHERE id = ?").param(id).query(Long.class)
        .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown developer"));
  }

  private Map<String, Object> params(long id) {
    return Map.of("t", id, "d", today());
  }

  private LocalDate today() {
    return LocalDate.now(clock);
  }

  private List<Person> people(String who, Map<String, Object> p) {
    return jdbc.sql("SELECT d.id, d.username, d.display_name, r.role_code FROM developer d LEFT JOIN developer_role r "
        + "ON r.developer_id = d.id AND r.valid_from <= :d AND (r.valid_to IS NULL OR r.valid_to > :d) WHERE " + who
        + " ORDER BY d.username, d.id").params(p).query(Person.class).list();
  }

  /** developer -> competency -> cell. */
  private Map<Long, Map<Long, Cell>> cells(String who, Map<String, Object> p) {
    Map<Long, Map<Long, Cell>> cells = new HashMap<>();
    jdbc.sql(CELLS + who).params(p).query(rs -> {
      cells.computeIfAbsent(rs.getLong("developer_id"), k -> new HashMap<>()).put(rs.getLong("competency_id"),
          cell(rs));
    });
    return cells;
  }

  private Cell cell(java.sql.ResultSet rs) throws java.sql.SQLException {
    BigDecimal proficiency = rs.getBigDecimal("proficiency");
    BigDecimal eci = rs.getBigDecimal("eci");
    return new Cell(rs.getLong("competency_id"), rs.getLong("score_id"), proficiency, eci,
        rs.getString("evidence_state"), proficiency != null && (eci == null || eci.compareTo(lowEci) < 0),
        rs.getLong("methodology_version_id"), rs.getString("scope_key"),
        rs.getObject("as_of", LocalDateTime.class).atOffset(ZoneOffset.UTC));
  }

  private static Cell cell(Map<Long, Map<Long, Cell>> cells, long developer, long competency) {
    Cell c = cells.getOrDefault(developer, Map.of()).get(competency);
    return c == null ? new Cell(competency, null, null, null, "MISSING", false, null, null, null) : c;
  }

  private static Gap gap(Target t, Cell c) {
    if (c.proficiency() == null) {
      return new Gap(t.competencyId(), t.code(), t.targetLevel(), "UNKNOWN", null, c);
    }
    BigDecimal gap = BigDecimal.valueOf(t.targetLevel()).subtract(c.proficiency());
    return new Gap(t.competencyId(), t.code(), t.targetLevel(), gap.signum() > 0 ? "GAP" : "MET", gap, c);
  }

  private static Priority priority(List<Gap> gaps) {
    Gap first = gaps.get(0);
    List<BigDecimal> below = gaps.stream().map(Gap::gap).filter(Objects::nonNull).filter(g -> g.signum() > 0).toList();
    boolean mixed = mixed(gaps.stream().map(Gap::result).filter(c -> c.proficiency() != null).toList());
    BigDecimal mean = mixed ? null : mean(below);
    return new Priority(first.competencyId(), first.competency(), gaps.size(), below.size(),
        (int) gaps.stream().filter(g -> g.gap() == null).count(), mean,
        mean == null ? null : mean.multiply(BigDecimal.valueOf(below.size())), mixed);
  }

  /** More than one methodology or scope among these results: never averaged or ranked together. */
  private static boolean mixed(List<Cell> results) {
    return results.stream().map(c -> c.methodologyId() + "/" + c.scopeKey()).distinct().count() > 1;
  }

  private static BigDecimal mean(List<BigDecimal> values) {
    return values.isEmpty() ? null : values.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
        .divide(BigDecimal.valueOf(values.size()), 2, RoundingMode.HALF_UP);
  }

  private static <T> Page<T> page(List<T> all, int page, int size) {
    long from = Math.min((long) page * size, all.size());
    return new Page<>(all.subList((int) from, (int) Math.min(from + size, all.size())), all.size(), page, size);
  }
}
