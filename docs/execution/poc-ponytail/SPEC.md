# Task: GitLab webhook intake core (Java 21, no frameworks)

Implement exactly this public API in `src/main/java/poc/WebhookIntake.java` (package `poc`):

```java
public final class WebhookIntake {
  public enum Status { ACCEPTED, DUPLICATE, REJECTED_UNAUTHENTICATED, REJECTED_UNSUPPORTED_EVENT, REJECTED_INVALID, REJECTED_TOO_LARGE }
  public record Result(Status status, String eventType, String eventUuid) {}
  public WebhookIntake(String secret, int maxBodyBytes, int maxRememberedEvents, java.time.Duration dedupeTtl, java.time.Clock clock)
  public Result receive(java.util.Map<String, String> headers, byte[] body)
}
```

Rules (evaluate in this order; first match wins):
1. `headers == null` or `body == null` -> REJECTED_INVALID.
2. `body.length > maxBodyBytes` -> REJECTED_TOO_LARGE.
3. Header `X-Gitlab-Token` missing/blank, or not equal to secret -> REJECTED_UNAUTHENTICATED. Compare in constant time on UTF-8 bytes.
4. Header `X-Gitlab-Event` not one of: `Push Hook`, `Tag Push Hook`, `Merge Request Hook`, `Note Hook`, `Pipeline Hook`, `Job Hook`, `System Hook` (exact, case-sensitive value) -> REJECTED_UNSUPPORTED_EVENT.
5. Header `X-Gitlab-Event-UUID` missing/blank -> REJECTED_INVALID.
6. If the UUID was remembered and `clock.instant()` is less than remembered-time + dedupeTtl -> DUPLICATE.
7. Otherwise -> ACCEPTED, and remember UUID with time `clock.instant()` (an expired UUID is accepted again and its time refreshed).

- Header NAMES are case-insensitive (`x-gitlab-token` == `X-Gitlab-Token`). Header values are used as given.
- Remember at most `maxRememberedEvents` UUIDs; when exceeded, evict the oldest-remembered one.
- ACCEPTED and DUPLICATE results carry eventType and eventUuid; all REJECTED_* results carry `null` for both.
- Constructor: secret null/blank, maxBodyBytes <= 0, maxRememberedEvents <= 0, dedupeTtl null/zero/negative, clock null -> `IllegalArgumentException`.
- Thread-safe: concurrent `receive` calls with the same new UUID yield exactly one ACCEPTED.

Definition of done (mandatory): `mvn -q -B verify` exits 0. The pom (do not weaken or edit it) enforces JaCoCo 100% line + 100% branch coverage and PIT 100% mutation score + 100% test strength. Put tests in `src/test/java/poc/`. JUnit 5 only; no new dependencies.
