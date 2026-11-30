package poc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public final class WebhookIntake {
  public enum Status { ACCEPTED, DUPLICATE, REJECTED_UNAUTHENTICATED, REJECTED_UNSUPPORTED_EVENT, REJECTED_INVALID, REJECTED_TOO_LARGE }

  public record Result(Status status, String eventType, String eventUuid) {}

  private static final Set<String> EVENTS = Set.of(
      "Push Hook", "Tag Push Hook", "Merge Request Hook", "Note Hook", "Pipeline Hook", "Job Hook", "System Hook");

  private final byte[] secret;
  private final int maxBodyBytes;
  private final int maxRemembered;
  private final Duration ttl;
  private final Clock clock;
  private final Map<String, Instant> seen = new LinkedHashMap<>();

  public WebhookIntake(String secret, int maxBodyBytes, int maxRememberedEvents, Duration dedupeTtl, Clock clock) {
    if (secret == null || secret.isBlank() || maxBodyBytes <= 0 || maxRememberedEvents <= 0
        || dedupeTtl == null || dedupeTtl.isZero() || dedupeTtl.isNegative() || clock == null) {
      throw new IllegalArgumentException("invalid configuration");
    }
    this.secret = secret.getBytes(StandardCharsets.UTF_8);
    this.maxBodyBytes = maxBodyBytes;
    this.maxRemembered = maxRememberedEvents;
    this.ttl = dedupeTtl;
    this.clock = clock;
  }

  public Result receive(Map<String, String> headers, byte[] body) {
    if (headers == null || body == null) {
      return reject(Status.REJECTED_INVALID);
    }
    if (body.length > maxBodyBytes) {
      return reject(Status.REJECTED_TOO_LARGE);
    }
    String token = header(headers, "X-Gitlab-Token");
    if (!MessageDigest.isEqual(secret, token.getBytes(StandardCharsets.UTF_8))) {
      return reject(Status.REJECTED_UNAUTHENTICATED);
    }
    String event = header(headers, "X-Gitlab-Event");
    if (!EVENTS.contains(event)) {
      return reject(Status.REJECTED_UNSUPPORTED_EVENT);
    }
    String uuid = header(headers, "X-Gitlab-Event-UUID");
    if (uuid.isBlank()) {
      return reject(Status.REJECTED_INVALID);
    }
    return remember(event, uuid);
  }

  private synchronized Result remember(String event, String uuid) {
    Instant now = clock.instant();
    Instant prev = seen.get(uuid);
    if (prev != null && now.isBefore(prev.plus(ttl))) {
      return new Result(Status.DUPLICATE, event, uuid);
    }
    seen.remove(uuid);
    seen.put(uuid, now);
    if (seen.size() > maxRemembered) {
      Iterator<String> it = seen.keySet().iterator();
      it.next();
      it.remove();
    }
    return new Result(Status.ACCEPTED, event, uuid);
  }

  private static Result reject(Status s) {
    return new Result(s, null, null);
  }

  private static String header(Map<String, String> headers, String name) {
    for (Map.Entry<String, String> e : headers.entrySet()) {
      if (name.equalsIgnoreCase(e.getKey())) {
        return java.util.Objects.requireNonNullElse(e.getValue(), "");
      }
    }
    return "";
  }
}
