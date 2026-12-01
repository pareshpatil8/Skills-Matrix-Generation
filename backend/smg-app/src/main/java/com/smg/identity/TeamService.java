package com.smg.identity;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import java.time.LocalDate;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Teams and dated memberships (DRD §4.1). Periods are [validFrom, validTo), never overlapping per team and developer. */
@Service
class TeamService {
  record Team(long id, String name, String description) {}

  record Member(long teamId, long developerId, LocalDate validFrom, LocalDate validTo) {}

  private final JdbcClient jdbc;
  private final AuditService audit;
  private final IdentityService identities;

  TeamService(JdbcClient jdbc, AuditService audit, IdentityService identities) {
    this.jdbc = jdbc;
    this.audit = audit;
    this.identities = identities;
  }

  @Transactional
  long create(String name, String description, String actor) {
    KeyHolder key = new GeneratedKeyHolder();
    unique(() -> jdbc.sql("INSERT INTO team (name, description) VALUES (?, ?)").params(name, description)
        .update(key, "id"));
    long id = key.getKey().longValue();
    audit.record(CONFIG, "TEAM_CREATED", SUCCESS, actor, "TEAM", String.valueOf(id), name);
    return id;
  }

  List<Team> list() {
    return jdbc.sql("SELECT id, name, description FROM team ORDER BY name").query(Team.class).list();
  }

  @Transactional
  void update(long id, String name, String description, String actor) {
    lockTeam(id);
    unique(() -> jdbc.sql("UPDATE team SET name = ?, description = ? WHERE id = ?").params(name, description, id)
        .update());
    audit.record(CONFIG, "TEAM_UPDATED", SUCCESS, actor, "TEAM", String.valueOf(id), name);
  }

  /** Only an empty team can go: membership history feeds historical assessment scopes. */
  @Transactional
  void delete(long id, String actor) {
    lockTeam(id);
    if (jdbc.sql("SELECT COUNT(*) FROM team_member WHERE team_id = ?").param(id).query(Long.class).single() > 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The team has memberships; remove them first");
    }
    jdbc.sql("DELETE FROM team WHERE id = ?").param(id).update();
    audit.record(CONFIG, "TEAM_DELETED", SUCCESS, actor, "TEAM", String.valueOf(id), null);
  }

  /** Members of a team; with {@code asOf}, only memberships valid on that day. */
  List<Member> members(long teamId, LocalDate asOf) {
    String sql = "SELECT team_id, developer_id, valid_from, valid_to FROM team_member WHERE team_id = :t";
    String valid = asOf == null ? "" : " AND valid_from <= :d AND (valid_to IS NULL OR valid_to > :d)";
    return jdbc.sql(sql + valid + " ORDER BY developer_id, valid_from")
        .params(java.util.Map.of("t", teamId, "d", asOf == null ? LocalDate.EPOCH : asOf)).query(Member.class).list();
  }

  /** Adds a membership of the canonical developer (a merged duplicate resolves to its canonical profile). */
  @Transactional
  long addMember(long teamId, long developerId, LocalDate from, LocalDate to, String actor) {
    lockTeam(teamId);
    long dev = identities.canonical(developerId);
    checkPeriod(teamId, dev, from, to, null);
    jdbc.sql("INSERT INTO team_member (team_id, developer_id, valid_from, valid_to) VALUES (?, ?, ?, ?)")
        .params(teamId, dev, from, to).update();
    audit.record(CONFIG, "TEAM_MEMBER_ADDED", SUCCESS, actor, "TEAM", String.valueOf(teamId), "developer " + dev
        + " " + from + ".." + to);
    return dev;
  }

  /** Changes the end of one membership period (null = open-ended). */
  @Transactional
  void endMember(long teamId, long developerId, LocalDate from, LocalDate to, String actor) {
    lockTeam(teamId);
    found(jdbc.sql("SELECT COUNT(*) FROM team_member WHERE team_id = ? AND developer_id = ? AND valid_from = ?")
        .params(teamId, developerId, from).query(Long.class).single().intValue(), "Unknown membership");
    checkPeriod(teamId, developerId, from, to, from);
    jdbc.sql("UPDATE team_member SET valid_to = ? WHERE team_id = ? AND developer_id = ? AND valid_from = ?")
        .params(to, teamId, developerId, from).update();
    audit.record(CONFIG, "TEAM_MEMBER_UPDATED", SUCCESS, actor, "TEAM", String.valueOf(teamId), "developer "
        + developerId + " " + from + ".." + to);
  }

  @Transactional
  void removeMember(long teamId, long developerId, LocalDate from, String actor) {
    found(jdbc.sql("DELETE FROM team_member WHERE team_id = ? AND developer_id = ? AND valid_from = ?")
        .params(teamId, developerId, from).update(), "Unknown membership");
    audit.record(CONFIG, "TEAM_MEMBER_REMOVED", SUCCESS, actor, "TEAM", String.valueOf(teamId), "developer "
        + developerId + " " + from);
  }

  private void checkPeriod(long teamId, long dev, LocalDate from, LocalDate to, LocalDate skip) {
    if (to != null && !to.isAfter(from)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "validTo must be after validFrom");
    }
    for (Member m : jdbc.sql("SELECT team_id, developer_id, valid_from, valid_to FROM team_member WHERE team_id = ? "
        + "AND developer_id = ?").params(teamId, dev).query(Member.class).list()) {
      if (!m.validFrom().equals(skip) && m.validFrom().isBefore(end(to)) && end(m.validTo()).isAfter(from)) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "The period overlaps another membership");
      }
    }
  }

  private static LocalDate end(LocalDate to) {
    return to == null ? LocalDate.MAX : to;
  }

  private void lockTeam(long id) {
    found(jdbc.sql("SELECT id FROM team WHERE id = ? FOR UPDATE").param(id).query(Long.class).list().size(),
        "Unknown team");
  }

  private static void found(int rows, String message) {
    if (rows == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
  }

  private static void unique(Runnable write) {
    try {
      write.run();
    } catch (DuplicateKeyException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A team with this name exists");
    }
  }
}
