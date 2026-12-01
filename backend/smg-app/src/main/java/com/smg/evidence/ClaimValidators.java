package com.smg.evidence;

import java.util.Map;
import java.util.regex.Pattern;

/** Typed claim validators keyed by claim type (CR-03): each checks its claim against the cited diff text. */
final class ClaimValidators {
  interface ClaimValidator {
    /** {@code span}: the cited added lines; {@code text}: every added line of the part (for configuration). Both
     * arrive without comments; string literals are dropped where a claim is about code, kept for SQL and config. */
    boolean supports(String path, String span, String text);
  }

  private static final String SQL = "(?i)\"[^\"]*\\b(select|insert|update|delete|where|values)\\b[^\"]*";
  private static final Pattern COMMIT_CALL = Pattern.compile("\\bcommit(Sync|Async)\\s*\\(");
  private static final Pattern AUTO_COMMIT_OFF =
      Pattern.compile("(?i)enable[._-]auto[._-]commit(_config)?[\"']?\\s*[:=,]\\s*[\"']?false");
  private static final Pattern TEST_PATH =
      Pattern.compile("(^|/)(src/test|tests?|__tests__)/|\\.(spec|test)\\.[jt]sx?$|Tests?\\.java$");
  private static final Pattern TEST_CASE = Pattern.compile("@Test\\b|\\b(it|describe|test)\\s*\\(");
  private static final Pattern PLACEHOLDER = Pattern.compile(SQL + "(\\?|:[A-Za-z_]\\w*|#\\{)");
  private static final Pattern CONCATENATION = Pattern.compile(SQL + "\"\\s*\\+\\s*[A-Za-z_]");

  static final Map<String, ClaimValidator> REGISTRY = Map.of(
      "KAFKA_MANUAL_COMMIT", (path, span, text) -> COMMIT_CALL.matcher(Code.withoutStrings(span)).find()
          && AUTO_COMMIT_OFF.matcher(text).find(),
      "UNIT_TEST_ADDED", (path, span, text) -> TEST_PATH.matcher(path).find()
          && TEST_CASE.matcher(Code.withoutStrings(span)).find(),
      "PARAMETERIZED_SQL", (path, span, text) -> PLACEHOLDER.matcher(span).find()
          && !CONCATENATION.matcher(span).find(),
      "SQL_STRING_CONCATENATION", (path, span, text) -> CONCATENATION.matcher(span).find());

  /** Claim types that cannot both hold on overlapping lines. */
  static final Map<String, String> OPPOSITE = Map.of("PARAMETERIZED_SQL", "SQL_STRING_CONCATENATION",
      "SQL_STRING_CONCATENATION", "PARAMETERIZED_SQL");

  private ClaimValidators() {
  }
}
