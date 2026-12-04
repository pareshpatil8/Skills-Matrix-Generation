package com.smg.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * PR-F043, AT-21 (Q70, CR-10 deferred): persistent derived assessment and operational records are kept indefinitely.
 * No production SQL may TRUNCATE a table, or DELETE with a date or age predicate, except the documented non-persistent
 * tables below. A DELETE by key (id, alias, endpoint) is an explicit user action, not a purge.
 */
class NoAgePurgeTest {
  /** A DELETE up to the end of its Java or SQL statement; "ON DELETE CASCADE" has no FROM and never matches. */
  static final Pattern STATEMENT = Pattern.compile("(?is)\\b(DELETE\\s+FROM|TRUNCATE\\s+TABLE)\\s+(\\w+)([^;]*)");
  static final Pattern TIME = Pattern.compile(
      "(?i)_at\\b|_until\\b|_from\\b|_to\\b|\\bdate|timestamp|expir|\\bolder\\b|\\bage\\b|interval|\\bnow\\b|current_|cutoff|clock|Instant|OffsetDateTime|LocalDate");
  /** Tables that are not persistent assessment or operational records, with the reason. None needed today. */
  static final Map<String, String> NON_PERSISTENT = Map.of(
      "spring_session", "HTTP session store, expires by session timeout",
      "spring_session_attributes", "HTTP session attributes, removed with the session");
  /** Deletes by full primary key that carry a date as part of the key, not as an age predicate. */
  static final Map<String, String> KEYED = Map.of(
      "team_member", "removes one membership by (team, developer, valid_from) key on an explicit manager action");

  static List<String> violations(String file, String text) {
    List<String> found = new ArrayList<>();
    Matcher m = STATEMENT.matcher(text);
    while (m.find()) {
      String table = m.group(2).toLowerCase();
      boolean truncate = m.group(1).toUpperCase().startsWith("TRUNCATE");
      boolean timed = TIME.matcher(m.group(3)).find();
      if ((truncate || timed) && !NON_PERSISTENT.containsKey(table) && !(timed && !truncate && KEYED.containsKey(table))) {
        found.add(file + ": " + m.group().strip());
      }
    }
    return found;
  }

  static List<String> scan(Path root, String glob) throws IOException {
    List<String> found = new ArrayList<>();
    try (Stream<Path> files = Files.walk(root)) {
      for (Path p : files.filter(f -> f.toString().endsWith(glob)).toList()) {
        found.addAll(violations(p.toString(), Files.readString(p)));
      }
    }
    return found;
  }

  @Test
  void productionCodeAndMigrationsHaveNoAgeBasedPurge() throws IOException {
    assertThat(Path.of("src/main/java")).isDirectory();
    assertThat(Path.of("../smg-db/src/main/resources/db/migration")).isDirectory();
    assertThat(scan(Path.of("src/main/java"), ".java")).isEmpty();
    assertThat(scan(Path.of("../smg-db/src/main/resources/db/migration"), ".sql")).isEmpty();
  }

  @Test
  void theScanSeesTheDeletesThatExist() throws IOException {
    String all = Files.readString(Path.of("src/main/java/com/smg/identity/TeamService.java"));
    assertThat(STATEMENT.matcher(all).find()).isTrue();
  }

  @Test
  void detectorFlagsAgeBasedPurges() {
    assertThat(violations("a", "jdbc.sql(\"DELETE FROM audit_event WHERE occurred_at < ?\")")).hasSize(1);
    assertThat(violations("a", "DELETE FROM analysis_task WHERE updated_at < SYSDATE - 30;")).hasSize(1);
    assertThat(violations("a", "delete from run\nwhere x < current_timestamp - interval '1' day;")).hasSize(1);
    assertThat(violations("a", "TRUNCATE TABLE evidence_item;")).hasSize(1);
    assertThat(violations("a", "TRUNCATE TABLE spring_session;")).isEmpty();
    assertThat(violations("a", "DELETE FROM team_member WHERE valid_from < ?;")).isEmpty();
    assertThat(violations("a", "DELETE FROM audit_event WHERE valid_from = ? AND age > 3;")).hasSize(1);
  }

  @Test
  void detectorAllowsKeyedAndDocumentedNonPersistentDeletes() {
    assertThat(violations("a", "DELETE FROM team WHERE id = ?;")).isEmpty();
    assertThat(violations("a", "DELETE FROM spring_session WHERE expiry_time < ?;")).isEmpty();
    assertThat(violations("a", "CONSTRAINT fk FOREIGN KEY (x) REFERENCES y (id) ON DELETE CASCADE;")).isEmpty();
    assertThat(violations("a", "DELETE FROM team_member WHERE team_id = ? AND valid_from = ?;")).isEmpty();
  }
}
