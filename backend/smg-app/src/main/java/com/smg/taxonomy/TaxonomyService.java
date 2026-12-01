package com.smg.taxonomy;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.smg.audit.AuditService;
import com.smg.taxonomy.Taxonomy.Comp;
import com.smg.taxonomy.Taxonomy.Ind;
import com.smg.taxonomy.Taxonomy.Model;
import com.smg.taxonomy.Taxonomy.Status;
import com.smg.taxonomy.Taxonomy.Target;
import com.smg.taxonomy.Taxonomy.Tech;
import com.smg.taxonomy.Taxonomy.Tree;
import com.smg.taxonomy.Taxonomy.Version;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Versioned taxonomy (PR-F004, F041). DRAFT is the only editable state; every edit takes a row lock on its version and
 * re-checks the status, so it cannot interleave with activation. ACTIVE and RETIRED never change, which is why their
 * content can sit in the cache forever: nothing invalidates it. The database allows one ACTIVE row (active_slot).
 */
@Service
public class TaxonomyService {
  private static final String VERSION = "SELECT v.id, v.name, v.status, v.experimental, u.username AS approved_by, "
      + "v.activated_at FROM taxonomy_version v LEFT JOIN app_user u ON u.id = v.approved_by";
  private static final String COMP_ID = "(SELECT id FROM competency WHERE taxonomy_version_id = ? AND code = ?)";

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final Cache<Long, Model> cache = Caffeine.newBuilder().maximumSize(16).build();

  TaxonomyService(JdbcClient jdbc, AuditService audit) {
    this.jdbc = jdbc;
    this.audit = audit;
  }

  // ---- reads ---------------------------------------------------------------------------------------------------

  public List<Version> versions() {
    return jdbc.sql(VERSION + " ORDER BY v.id").query(Version.class).list();
  }

  public Version version(long id) {
    return jdbc.sql(VERSION + " WHERE v.id = ?").param(id).query(Version.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown taxonomy version"));
  }

  /** The version is always read fresh (status changes on retirement); only the immutable content is cached. */
  public Tree tree(long id) {
    Version v = version(id);
    return new Tree(v, v.status() == Status.DRAFT ? load(id) : cache.get(id, this::load));
  }

  public Tree active() {
    return tree(activeId().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No ACTIVE taxonomy")));
  }

  private Optional<Long> activeId() {
    return jdbc.sql("SELECT id FROM taxonomy_version WHERE status = 'ACTIVE'").query(Long.class).optional();
  }

  private Model load(long id) {
    return new Model(
        jdbc.sql("SELECT code, name FROM technology WHERE taxonomy_version_id = ? ORDER BY code").param(id)
            .query(Tech.class).list(),
        jdbc.sql("SELECT t.code AS technology_code, c.code, c.name FROM competency c "
            + "JOIN technology t ON t.id = c.technology_id WHERE c.taxonomy_version_id = ? ORDER BY c.code")
            .param(id).query(Comp.class).list(),
        jdbc.sql("SELECT c.code AS competency_code, i.code, i.name, i.description FROM competency_indicator i "
            + "JOIN competency c ON c.id = i.competency_id WHERE c.taxonomy_version_id = ? ORDER BY c.code, i.code")
            .param(id).query(Ind.class).list(),
        jdbc.sql("SELECT r.role_code, c.code AS competency_code, r.target_level FROM role_target r "
            + "JOIN competency c ON c.id = r.competency_id WHERE r.taxonomy_version_id = ? "
            + "ORDER BY r.role_code, c.code").param(id).query(Target.class).list());
  }

  // ---- lifecycle -----------------------------------------------------------------------------------------------

  /** Clone of the ACTIVE version into a new DRAFT. */
  @Transactional
  public long cloneActive(String name, String actor) {
    long from = activeId().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "No ACTIVE taxonomy to clone"));
    return createDraft(name, cache.get(from, this::load), "TAXONOMY_CLONED", "from " + from, actor);
  }

  /** New DRAFT with the given content (clone and import). The content must already be valid. */
  @Transactional
  public long createDraft(String name, Model model, String action, String reason, String actor) {
    String n = Objects.toString(name, "").strip();
    if (n.isEmpty() || n.length() > 100) {
      throw bad("A name of 1 to 100 characters is required");
    }
    write("INSERT INTO taxonomy_version (name, status, created_by) VALUES (?, 'DRAFT', ?)", n, actor);
    long id = jdbc.sql("SELECT id FROM taxonomy_version WHERE name = ?").param(n).query(Long.class).single();
    model.technologies().forEach(t -> insert(id, t));
    model.competencies().forEach(c -> insert(id, c));
    model.indicators().forEach(i -> insert(id, i));
    model.roleTargets().forEach(r -> upsert(id, r));
    audit.record(CONFIG, action, SUCCESS, actor, "TAXONOMY", String.valueOf(id), reason);
    return id;
  }

  /**
   * DRAFT to ACTIVE, retiring the previous ACTIVE one; records approver and time (PR-F041). All version rows are locked
   * in id order, so concurrent activations queue up instead of deadlocking. The user who created the draft (import or
   * clone) cannot activate it.
   */
  @Transactional(noRollbackFor = SelfDecision.class)
  public void activate(long id, String actor) {
    jdbc.sql("SELECT id FROM taxonomy_version ORDER BY id FOR UPDATE").query(Long.class).list();
    Version v = version(id);
    if (v.status() != Status.DRAFT) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a DRAFT taxonomy can be activated");
    }
    long indicators = jdbc.sql("SELECT COUNT(*) FROM competency_indicator i JOIN competency c ON c.id = i.competency_id "
        + "WHERE c.taxonomy_version_id = ?").param(id).query(Long.class).single();
    if (indicators == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A taxonomy without indicators cannot be activated");
    }
    if (jdbc.sql("SELECT COUNT(*) FROM taxonomy_version WHERE id = ? AND created_by = ?").params(id, actor)
        .query(Long.class).single() > 0) {
      String reason = "The creator of a taxonomy version cannot activate it";
      audit.record(CONFIG, "TAXONOMY_ACTIVATED", DENIED, actor, "TAXONOMY", String.valueOf(id), reason);
      throw new SelfDecision(reason);
    }
    jdbc.sql("UPDATE taxonomy_version SET status = 'RETIRED', active_slot = NULL WHERE status = 'ACTIVE'").update();
    jdbc.sql("UPDATE taxonomy_version SET status = 'ACTIVE', active_slot = 1, activated_at = CURRENT_TIMESTAMP, "
        + "approved_by = (SELECT id FROM app_user WHERE username = ?) WHERE id = ?").params(actor, id).update();
    audit.record(CONFIG, "TAXONOMY_ACTIVATED", SUCCESS, actor, "TAXONOMY", String.valueOf(id), v.name());
  }

  // ---- DRAFT edits (all audited) -------------------------------------------------------------------------------

  @Transactional
  void addTechnology(long v, Tech t, String actor) {
    draft(v);
    insert(v, t);
    changed(v, "TECHNOLOGY_CREATED", actor, t.code());
  }

  @Transactional
  void renameTechnology(long v, String code, String name, String actor) {
    draft(v);
    write("UPDATE technology SET name = ? WHERE taxonomy_version_id = ? AND code = ?", name, v, code);
    changed(v, "TECHNOLOGY_UPDATED", actor, code);
  }

  @Transactional
  void deleteTechnology(long v, String code, String actor) {
    draft(v);
    write("DELETE FROM technology WHERE taxonomy_version_id = ? AND code = ?", v, code);
    changed(v, "TECHNOLOGY_DELETED", actor, code);
  }

  @Transactional
  void addCompetency(long v, Comp c, String actor) {
    draft(v);
    insert(v, c);
    changed(v, "COMPETENCY_CREATED", actor, c.code());
  }

  @Transactional
  void renameCompetency(long v, String code, String name, String actor) {
    draft(v);
    write("UPDATE competency SET name = ? WHERE taxonomy_version_id = ? AND code = ?", name, v, code);
    changed(v, "COMPETENCY_UPDATED", actor, code);
  }

  @Transactional
  void deleteCompetency(long v, String code, String actor) {
    draft(v);
    write("DELETE FROM competency WHERE taxonomy_version_id = ? AND code = ?", v, code);
    changed(v, "COMPETENCY_DELETED", actor, code);
  }

  @Transactional
  void addIndicator(long v, Ind i, String actor) {
    draft(v);
    insert(v, i);
    changed(v, "INDICATOR_CREATED", actor, i.competencyCode() + "/" + i.code());
  }

  @Transactional
  void updateIndicator(long v, String competency, String code, String name, String description, String actor) {
    draft(v);
    write("UPDATE competency_indicator SET name = ?, description = ? WHERE code = ? AND competency_id = " + COMP_ID,
        name, description, code, v, competency);
    changed(v, "INDICATOR_UPDATED", actor, competency + "/" + code);
  }

  @Transactional
  void deleteIndicator(long v, String competency, String code, String actor) {
    draft(v);
    write("DELETE FROM competency_indicator WHERE code = ? AND competency_id = " + COMP_ID, code, v, competency);
    changed(v, "INDICATOR_DELETED", actor, competency + "/" + code);
  }

  /** Sets (or replaces) the target level of a role for a competency. */
  @Transactional
  void setTarget(long v, Target t, String actor) {
    draft(v);
    upsert(v, t);
    changed(v, "ROLE_TARGET_SET", actor, t.roleCode() + "/" + t.competencyCode() + "=" + t.targetLevel());
  }

  @Transactional
  void deleteTarget(long v, String role, String competency, String actor) {
    draft(v);
    write("DELETE FROM role_target WHERE role_code = ? AND competency_id = " + COMP_ID, role, v, competency);
    changed(v, "ROLE_TARGET_DELETED", actor, role + "/" + competency);
  }

  // ---- helpers -------------------------------------------------------------------------------------------------

  /** Row-locks the version and refuses anything but DRAFT. */
  private void draft(long v) {
    String status = jdbc.sql("SELECT status FROM taxonomy_version WHERE id = ? FOR UPDATE").param(v).query(String.class)
        .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown taxonomy version"));
    if (!status.equals(Status.DRAFT.name())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a DRAFT taxonomy can be changed");
    }
  }

  private void changed(long v, String action, String actor, String detail) {
    audit.record(CONFIG, action, SUCCESS, actor, "TAXONOMY", String.valueOf(v), detail);
  }

  /** One row or 404; a duplicate code or a node that still has children is a 409. */
  private void write(String sql, Object... params) {
    int rows;
    try {
      rows = jdbc.sql(sql).params(params).update();
    } catch (DataIntegrityViolationException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Duplicate code, or still referenced by other nodes");
    }
    if (rows == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown taxonomy node");
    }
  }

  private void insert(long v, Tech t) {
    write("INSERT INTO technology (taxonomy_version_id, code, name) VALUES (?, ?, ?)", v, t.code(), t.name());
  }

  private void insert(long v, Comp c) {
    write("INSERT INTO competency (taxonomy_version_id, technology_id, code, name) VALUES (?, ?, ?, ?)", v,
        id("technology", v, c.technologyCode()), c.code(), c.name());
  }

  private void insert(long v, Ind i) {
    write("INSERT INTO competency_indicator (competency_id, code, name, description) VALUES (?, ?, ?, ?)",
        id("competency", v, i.competencyCode()), i.code(), i.name(), i.description());
  }

  private void upsert(long v, Target t) {
    long competency = id("competency", v, t.competencyCode());
    int rows = jdbc.sql("UPDATE role_target SET target_level = ? WHERE taxonomy_version_id = ? AND role_code = ? "
        + "AND competency_id = ?").params(t.targetLevel(), v, t.roleCode(), competency).update();
    if (rows == 0) {
      write("INSERT INTO role_target (taxonomy_version_id, role_code, competency_id, target_level) VALUES (?, ?, ?, ?)",
          v, t.roleCode(), competency, t.targetLevel());
    }
  }

  private long id(String table, long v, String code) {
    return jdbc.sql("SELECT id FROM " + table + " WHERE taxonomy_version_id = ? AND code = ?").params(v, code)
        .query(Long.class).optional().orElseThrow(() -> bad("Unknown " + table + " " + code));
  }

  private static ResponseStatusException bad(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
