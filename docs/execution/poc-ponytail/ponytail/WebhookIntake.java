package poc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public final class WebhookIntake {
  public enum Status { ACCEPTED, DUPLICATE, REJECTED_UNAUTHENTICATED, REJECTED_UNSUPPORTED_EVENT, REJECTED_INVALID, REJECTED_TOO_LARGE }

  public record Result(Status status, String eventType, String eventUuid) {}

  private static final Set<String> EVENTS = Set.of("Push Hook", "Tag Push Hook", "Merge Request Hook",
      "Note Hook", "Pipeline Hook", "Job Hook", "System Hook");

  private final byte[] secret;
  private final int maxBodyBytes;
  private final Duration dedupeTtl;
  private final Clock clock;
  private final Map<String, Instant> seen;

  public WebhookIntake(String secret, int maxBodyBytes, int maxRememberedEvents, Duration dedupeTtl, Clock clock) {
    if (secret == null || secret.isBlank() || maxBodyBytes <= 0 || maxRememberedEvents <= 0
        || dedupeTtl == null || dedupeTtl.isZero() || dedupeTtl.isNegative() || clock == null) {
      throw new IllegalArgumentException("invalid configuration");
    }
    this.secret = secret.getBytes(StandardCharsets.UTF_8);
    this.maxBodyBytes = maxBodyBytes;
    this.dedupeTtl = dedupeTtl;
    this.clock = clock;
    this.seen = new LinkedHashMap<>() {
      @Override
      protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
        return size() > maxRememberedEvents;
      }
    };
  }

  public synchronized Result receive(Map<String, String> headers, byte[] body) {
    if (headers == null || body == null) return reject(Status.REJECTED_INVALID);
    if (body.length > maxBodyBytes) return reject(Status.REJECTED_TOO_LARGE);
    String token = header(headers, "X-Gitlab-Token");
    if (token.isBlank()
        || !MessageDigest.isEqual(secret, token.getBytes(StandardCharsets.UTF_8))) {
      return reject(Status.REJECTED_UNAUTHENTICATED);
    }
    String type = header(headers, "X-Gitlab-Event");
    if (!EVENTS.contains(type)) return reject(Status.REJECTED_UNSUPPORTED_EVENT);
    String uuid = header(headers, "X-Gitlab-Event-UUID");
    if (uuid.isBlank()) return reject(Status.REJECTED_INVALID);
    Instant now = clock.instant();
    Instant before = seen.get(uuid);
    if (before != null && now.isBefore(before.plus(dedupeTtl))) {
      return new Result(Status.DUPLICATE, type, uuid);
    }
    seen.remove(uuid); // re-insert so a refreshed UUID counts as newest for eviction
    seen.put(uuid, now);
    return new Result(Status.ACCEPTED, type, uuid);
  }

  private static Result reject(Status s) {
    return new Result(s, null, null);
  }

  private static String header(Map<String, String> headers, String name) {
    for (Map.Entry<String, String> e : headers.entrySet()) {
      if (name.equalsIgnoreCase(e.getKey())) return e.getValue() == null ? "" : e.getValue();
    }
    return ""; // missing header behaves like a blank one
  }
}
