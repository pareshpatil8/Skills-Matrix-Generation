package com.smg.assessment;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Saved assessment profiles (PR-F008). Versions are only ever appended, so a version a run used never changes. */
@Service
class ProfileService {
  static final JsonMapper JSON = JsonMapper.builder().build();

  record Created(long profileId, int versionNo) {
  }

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;
  private final AuditService audit;

  ProfileService(JdbcClient jdbc, PlatformTransactionManager txManager, AuditService audit) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txManager);
    this.audit = audit;
  }

  Created create(String name, Selectors selectors, String actor) {
    Created created;
    try {
      created = tx.execute(s -> {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO assessment_profile (name, owner_id) VALUES (?, (SELECT id FROM app_user WHERE username = ?))")
            .params(name, actor).update(key, "id");
        long id = key.getKey().longValue();
        return new Created(id, append(id, 1, selectors));
      });
    } catch (DuplicateKeyException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A profile with this name exists");
    }
    audit.record(CONFIG, "PROFILE_CREATED", SUCCESS, actor, "PROFILE", String.valueOf(created.profileId()), name);
    return created;
  }

  /** Appends a version and makes it current; returns its number. */
  int addVersion(long profileId, Selectors selectors, String actor) {
    int no = tx.execute(s -> {
      jdbc.sql("SELECT id FROM assessment_profile WHERE id = ? FOR UPDATE").param(profileId).query(Long.class)
          .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown profile"));
      int next = jdbc.sql("SELECT MAX(version_no) FROM profile_version WHERE profile_id = ?").param(profileId)
          .query(Integer.class).single() + 1;
      return append(profileId, next, selectors);
    });
    audit.record(CONFIG, "PROFILE_VERSION_ADDED", SUCCESS, actor, "PROFILE", String.valueOf(profileId), "v" + no);
    return no;
  }

  private int append(long profileId, int no, Selectors selectors) {
    KeyHolder key = new GeneratedKeyHolder();
    jdbc.sql("INSERT INTO profile_version (profile_id, version_no, selectors_json) VALUES (?, ?, ?)")
        .params(profileId, no, JSON.writeValueAsString(selectors)).update(key, "id");
    jdbc.sql("UPDATE assessment_profile SET current_version_id = ? WHERE id = ?")
        .params(key.getKey().longValue(), profileId).update();
    return no;
  }
}
