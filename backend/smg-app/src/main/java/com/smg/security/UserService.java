package com.smg.security;

import static com.smg.audit.AuditService.Category.SECURITY;
import static com.smg.audit.AuditService.Outcome.DENIED;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Application-managed accounts (PRD UI-01): credentials, lockout, roles, last-admin protection, session revocation. */
@Service
class UserService implements UserDetailsService {
  record UserView(long id, String username, String displayName, String status, List<String> roles) {}

  /** {@code id} is the table's internal key, never the session id that the cookie carries. */
  record SessionView(String id, String username, OffsetDateTime createdAt, OffsetDateTime lastAccessAt,
      OffsetDateTime expiresAt) {}

  private record Account(long id, String username, String displayName, String status) {}

  private record Grant(long userId, String role) {}

  static final Pattern USERNAME = Pattern.compile("[a-z0-9._@-]{3,100}");
  private static final List<Pattern> CHAR_CLASSES = Stream.of("\\p{Lower}", "\\p{Upper}", "\\d", "[^\\p{Alnum}]")
      .map(Pattern::compile).toList();

  private final JdbcClient jdbc;
  private final PasswordEncoder encoder;
  private final AuditService audit;
  private final FindByIndexNameSessionRepository<?> sessions;
  private final int maxFailedLogins;
  private final Duration lockoutDuration;
  private final Clock clock;

  UserService(JdbcClient jdbc, PasswordEncoder encoder, AuditService audit, FindByIndexNameSessionRepository<?> sessions,
      @Value("${smg.security.max-failed-logins}") int maxFailedLogins,
      @Value("${smg.security.lockout-duration}") Duration lockoutDuration, Clock clock) {
    this.jdbc = jdbc;
    this.encoder = encoder;
    this.audit = audit;
    this.sessions = sessions;
    this.maxFailedLogins = maxFailedLogins;
    this.lockoutDuration = lockoutDuration;
    this.clock = clock;
  }

  /** Password policy: 12+ characters, at most 72 bytes (bcrypt limit), 3 of 4 character classes, no username. */
  static boolean acceptablePassword(String password, String username) {
    long classes = CHAR_CLASSES.stream().filter(p -> p.matcher(password).find()).count();
    return password.length() >= 12 && password.getBytes(StandardCharsets.UTF_8).length <= 72 && classes >= 3
        && !password.toLowerCase(Locale.ROOT).contains(username);
  }

  /** Status is checked after the password (post-authentication), so locked/disabled accounts cost the same time. */
  @Override
  public UserDetails loadUserByUsername(String username) {
    autoUnlock(username);
    record Row(long id, String passwordHash, String status) {}
    Row row = jdbc.sql("SELECT id, password_hash, status FROM app_user WHERE username = ?").param(username)
        .query(Row.class).optional().orElseThrow(() -> new UsernameNotFoundException("unknown"));
    String[] permissions = jdbc.sql("SELECT DISTINCT p.code FROM app_user_role ur "
            + "JOIN app_role_permission rp ON rp.role_id = ur.role_id JOIN app_permission p ON p.id = rp.permission_id "
            + "WHERE ur.user_id = ?").param(row.id()).query(String.class).list().toArray(String[]::new);
    return User.withUsername(username).password(row.passwordHash()).authorities(permissions)
        .disabled("DISABLED".equals(row.status())).accountLocked("LOCKED".equals(row.status())).build();
  }

  /** Runs for every attempt (unknown names update zero rows) so timing does not reveal the account state. */
  private void autoUnlock(String username) {
    int rows = jdbc.sql("UPDATE app_user SET status = 'ACTIVE', failed_login_count = 0, locked_until = NULL, "
            + "updated_at = CURRENT_TIMESTAMP, row_version = row_version + 1 "
            + "WHERE username = ? AND status = 'LOCKED' AND locked_until <= ?").params(username, now()).update();
    if (rows == 1) {
      audit.record(SECURITY, "AUTO_UNLOCK", SUCCESS, username, "USER", username, "lockout expired");
    }
  }

  private OffsetDateTime now() {
    return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  String displayName(String username) {
    return jdbc.sql("SELECT display_name FROM app_user WHERE username = ?").param(username).query(String.class).single();
  }

  long count() {
    return jdbc.sql("SELECT COUNT(*) FROM app_user").query(Long.class).single();
  }

  /** Resets the counter; false when the account is no longer ACTIVE (locked or disabled since the status was read). */
  boolean loginSucceeded(String username) {
    return jdbc.sql("UPDATE app_user SET failed_login_count = 0 WHERE username = ? AND status = 'ACTIVE'")
        .param(username).update() == 1;
  }

  /** Counts a bad password for an active account under a row lock, so exactly one attempt locks it and is audited. */
  @Transactional
  void loginFailed(String username) {
    jdbc.sql("SELECT failed_login_count FROM app_user WHERE username = ? AND status = 'ACTIVE' FOR UPDATE")
        .param(username).query(Integer.class).optional().ifPresent(count -> {
          boolean lock = count + 1 >= maxFailedLogins;
          jdbc.sql("UPDATE app_user SET failed_login_count = ?, status = ?, locked_until = ?, "
                  + "updated_at = CURRENT_TIMESTAMP, row_version = row_version + 1 WHERE username = ?")
              .params(count + 1, lock ? "LOCKED" : "ACTIVE", lock ? now().plus(lockoutDuration) : null, username).update();
          if (lock) {
            audit.record(SECURITY, "ACCOUNT_LOCKED", SUCCESS, username, "USER", username, "too many failed logins");
          }
        });
  }

  /** Nobody changes their own roles or status (threat row 4). Not transactional: the audit row must survive the 403. */
  void refuseSelf(long id, String actor) {
    String name = username(id);
    if (name.equals(actor)) {
      audit.record(SECURITY, "SELF_CHANGE_DENIED", DENIED, actor, "USER", name, "own roles or status");
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You cannot change your own roles or status");
    }
  }

  List<UserView> list() {
    Map<Long, List<String>> roles = jdbc.sql("SELECT ur.user_id, r.code AS role FROM app_user_role ur "
            + "JOIN app_role r ON r.id = ur.role_id ORDER BY r.code").query(Grant.class).list().stream()
        .collect(Collectors.groupingBy(Grant::userId, Collectors.mapping(Grant::role, Collectors.toList())));
    return jdbc.sql("SELECT id, username, display_name, status FROM app_user ORDER BY username").query(Account.class)
        .list().stream()
        .map(a -> new UserView(a.id(), a.username(), a.displayName(), a.status(), roles.getOrDefault(a.id(), List.of())))
        .toList();
  }

  /** Live sessions of signed-in users, latest first. shortcut: capped at 500 rows, no paging; add it beyond that. */
  List<SessionView> activeSessions() {
    return jdbc.sql("SELECT PRIMARY_ID, PRINCIPAL_NAME, CREATION_TIME, LAST_ACCESS_TIME, EXPIRY_TIME FROM SPRING_SESSION "
            + "WHERE EXPIRY_TIME > ? AND PRINCIPAL_NAME IS NOT NULL ORDER BY LAST_ACCESS_TIME DESC, PRIMARY_ID "
            + "FETCH FIRST 500 ROWS ONLY").param(clock.millis())
        .query((rs, n) -> new SessionView(rs.getString(1), rs.getString(2), millis(rs.getLong(3)),
            millis(rs.getLong(4)), millis(rs.getLong(5)))).list();
  }

  private static OffsetDateTime millis(long epochMillis) {
    return OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
  }

  /** Ends one session (by {@link SessionView#id}); the user can sign in again. Audited. */
  @Transactional
  void revokeSession(String id, String actor) {
    record Row(String sessionId, String username) {}
    Row row = jdbc.sql("SELECT SESSION_ID, PRINCIPAL_NAME AS username FROM SPRING_SESSION WHERE PRIMARY_ID = ? "
            + "AND PRINCIPAL_NAME IS NOT NULL").param(id).query(Row.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown session"));
    sessions.deleteById(row.sessionId());
    audit.record(SECURITY, "SESSION_REVOKED", SUCCESS, actor, "USER", row.username(), "session ended by an administrator");
  }

  /** Role codes a user can be granted. */
  List<String> roles() {
    return jdbc.sql("SELECT code FROM app_role ORDER BY code").query(String.class).list();
  }

  @Transactional
  long create(String username, String displayName, String password, List<String> roles, String actor) {
    String name = username.toLowerCase(Locale.ROOT);
    if (!USERNAME.matcher(name).matches()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Username must be 3-100 characters of a-z 0-9 . _ @ -");
    }
    if (!acceptablePassword(password, name)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must be 12-72 bytes, use 3 of: lower case, "
          + "upper case, digit, symbol, and must not contain the username");
    }
    try {
      jdbc.sql("INSERT INTO app_user (username, display_name, password_hash) VALUES (?, ?, ?)")
          .params(name, displayName, encoder.encode(password)).update();
    } catch (DuplicateKeyException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Username already exists");
    }
    long id = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(name).query(Long.class).single();
    audit.record(SECURITY, "USER_CREATED", SUCCESS, actor, "USER", name, null);
    roles.forEach(role -> grant(id, role, actor));
    return id;
  }

  /** ACTIVE also unlocks. Any change ends the user's sessions; refuses to leave no active user administrator. */
  @Transactional
  void setStatus(long id, String status, String actor) {
    long manageUsers = lockAdmins();
    String name = username(id);
    jdbc.sql("UPDATE app_user SET status = ?, failed_login_count = 0, locked_until = NULL, updated_at = CURRENT_TIMESTAMP, "
        + "row_version = row_version + 1 WHERE id = ?").params(status, id).update();
    requireActiveAdmin(manageUsers);
    revokeSessions(name);
    audit.record(SECURITY, "USER_STATUS_CHANGED", SUCCESS, actor, "USER", name, status);
  }

  /** Admin unlock of a LOCKED account only (DISABLED stays disabled). */
  @Transactional
  void unlock(long id, String actor) {
    String name = username(id);
    int rows = jdbc.sql("UPDATE app_user SET status = 'ACTIVE', failed_login_count = 0, locked_until = NULL, "
        + "updated_at = CURRENT_TIMESTAMP, row_version = row_version + 1 WHERE id = ? AND status = 'LOCKED'")
        .param(id).update();
    if (rows == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Account is not locked");
    }
    audit.record(SECURITY, "ADMIN_UNLOCK", SUCCESS, actor, "USER", name, null);
  }

  /** Idempotent: granting a held role changes nothing. */
  @Transactional
  void grant(long id, String role, String actor) {
    String name = username(id);
    try {
      int rows = jdbc.sql("INSERT INTO app_user_role (user_id, role_id, granted_by) "
              + "SELECT ?, r.id, (SELECT id FROM app_user WHERE username = ?) FROM app_role r WHERE r.code = ?")
          .params(id, actor, role).update();
      if (rows == 0) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown role");
      }
    } catch (DuplicateKeyException e) {
      return;
    }
    revokeSessions(name);
    audit.record(SECURITY, "ROLE_GRANTED", SUCCESS, actor, "USER", name, role);
  }

  @Transactional
  void revoke(long id, String role, String actor) {
    long manageUsers = lockAdmins();
    String name = username(id);
    int rows = jdbc.sql("DELETE FROM app_user_role WHERE user_id = ? AND role_id = (SELECT id FROM app_role WHERE code = ?)")
        .params(id, role).update();
    if (rows == 0) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not granted");
    }
    requireActiveAdmin(manageUsers);
    revokeSessions(name);
    audit.record(SECURITY, "ROLE_REVOKED", SUCCESS, actor, "USER", name, role);
  }

  private String username(long id) {
    return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).optional()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown user"));
  }

  /** Serialises changes that can remove an administrator (two concurrent removals cannot both pass); returns the id. */
  private long lockAdmins() {
    return jdbc.sql("SELECT id FROM app_permission WHERE code = 'MANAGE_USERS' FOR UPDATE").query(Long.class).single();
  }

  private void requireActiveAdmin(long manageUsers) {
    long admins = jdbc.sql("SELECT COUNT(DISTINCT u.id) FROM app_user u JOIN app_user_role ur ON ur.user_id = u.id "
            + "JOIN app_role_permission rp ON rp.role_id = ur.role_id "
            + "WHERE rp.permission_id = ? AND u.status = 'ACTIVE'").param(manageUsers).query(Long.class).single();
    if (admins == 0) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "The last active user administrator cannot be removed");
    }
  }

  /** Authorities are fixed at login, so any account or role change ends the user's sessions (threat model row 2). */
  private void revokeSessions(String username) {
    sessions.findByPrincipalName(username).keySet().forEach(sessions::deleteById);
  }
}
