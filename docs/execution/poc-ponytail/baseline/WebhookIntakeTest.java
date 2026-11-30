package poc;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import poc.WebhookIntake.Result;
import poc.WebhookIntake.Status;

class WebhookIntakeTest {
  static final class MutableClock extends Clock {
    Instant now = Instant.parse("2025-01-01T00:00:00Z");
    public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(java.time.ZoneId z) { return this; }
    public Instant instant() { return now; }
  }

  final MutableClock clock = new MutableClock();
  final Duration ttl = Duration.ofSeconds(10);
  final WebhookIntake intake = new WebhookIntake("s3cret", 10, 2, ttl, clock);
  final byte[] body = new byte[0];

  Map<String, String> h(String token, String event, String uuid) {
    Map<String, String> m = new HashMap<>();
    if (token != null) m.put("X-Gitlab-Token", token);
    if (event != null) m.put("X-Gitlab-Event", event);
    if (uuid != null) m.put("X-Gitlab-Event-UUID", uuid);
    return m;
  }

  Map<String, String> ok(String uuid) { return h("s3cret", "Push Hook", uuid); }

  static void assertRejected(Status s, Result r) {
    assertEquals(new Result(s, null, null), r);
  }

  @Test void nullInputs() {
    assertRejected(Status.REJECTED_INVALID, intake.receive(null, body));
    assertRejected(Status.REJECTED_INVALID, intake.receive(ok("a"), null));
  }

  @Test void bodySize() {
    assertEquals(Status.ACCEPTED, intake.receive(ok("a"), new byte[10]).status());
    assertRejected(Status.REJECTED_TOO_LARGE, intake.receive(ok("b"), new byte[11]));
    // size check precedes auth
    assertRejected(Status.REJECTED_TOO_LARGE, intake.receive(h(null, null, null), new byte[11]));
  }

  @Test void auth() {
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(h(null, "Push Hook", "a"), body));
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(h("", "Push Hook", "a"), body));
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(h("  ", "Push Hook", "a"), body));
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(h("wrong", "Push Hook", "a"), body));
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(h("s3cre", "Push Hook", "a"), body));
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(h("s3cretx", "Push Hook", "a"), body));
    // auth precedes event check
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(h("bad", "Nope", null), body));
  }

  @Test void utf8Secret() {
    WebhookIntake i = new WebhookIntake("sé", 10, 2, ttl, clock);
    assertEquals(Status.ACCEPTED, i.receive(h("sé", "Push Hook", "a"), body).status());
    assertRejected(Status.REJECTED_UNAUTHENTICATED, i.receive(h("se", "Push Hook", "b"), body));
  }

  @Test void events() {
    int n = 0;
    for (String e : List.of("Push Hook", "Tag Push Hook", "Merge Request Hook", "Note Hook",
        "Pipeline Hook", "Job Hook", "System Hook")) {
      Result r = intake.receive(h("s3cret", e, "u" + n++), body);
      assertEquals(new Result(Status.ACCEPTED, e, "u" + (n - 1)), r);
    }
    for (String e : new String[] {null, "", "push hook", "Push Hook ", "Issue Hook"}) {
      assertRejected(Status.REJECTED_UNSUPPORTED_EVENT, intake.receive(h("s3cret", e, "x"), body));
    }
    // event check precedes uuid check
    assertRejected(Status.REJECTED_UNSUPPORTED_EVENT, intake.receive(h("s3cret", "Nope", null), body));
  }

  @Test void uuidRequired() {
    assertRejected(Status.REJECTED_INVALID, intake.receive(ok(null), body));
    assertRejected(Status.REJECTED_INVALID, intake.receive(ok(""), body));
    assertRejected(Status.REJECTED_INVALID, intake.receive(ok("  "), body));
  }

  @Test void headerNamesCaseInsensitive() {
    Map<String, String> m = new HashMap<>();
    m.put("x-gitlab-token", "s3cret");
    m.put("X-GITLAB-EVENT", "Job Hook");
    m.put("x-Gitlab-event-uuid", "u1");
    m.put(null, "ignored");
    m.put("Other", "v");
    assertEquals(new Result(Status.ACCEPTED, "Job Hook", "u1"), intake.receive(m, body));
  }

  @Test void nullHeaderValuesTreatedAsMissing() {
    Map<String, String> m = ok("a");
    m.put("X-Gitlab-Token", null);
    assertRejected(Status.REJECTED_UNAUTHENTICATED, intake.receive(m, body));
    m = ok("a");
    m.put("X-Gitlab-Event", null);
    assertRejected(Status.REJECTED_UNSUPPORTED_EVENT, intake.receive(m, body));
    m = ok("a");
    m.put("X-Gitlab-Event-UUID", null);
    assertRejected(Status.REJECTED_INVALID, intake.receive(m, body));
  }

  @Test void duplicateAndTtl() {
    assertEquals(new Result(Status.ACCEPTED, "Push Hook", "a"), intake.receive(ok("a"), body));
    assertEquals(new Result(Status.DUPLICATE, "Push Hook", "a"), intake.receive(ok("a"), body));
    clock.now = clock.now.plusSeconds(9);
    assertEquals(Status.DUPLICATE, intake.receive(ok("a"), body).status());
    clock.now = clock.now.plusSeconds(1); // exactly ttl: expired
    assertEquals(Status.ACCEPTED, intake.receive(ok("a"), body).status());
    // time refreshed
    clock.now = clock.now.plusSeconds(9);
    assertEquals(Status.DUPLICATE, intake.receive(ok("a"), body).status());
  }

  @Test void duplicateReportsCurrentEventType() {
    intake.receive(ok("a"), body);
    assertEquals(new Result(Status.DUPLICATE, "Job Hook", "a"),
        intake.receive(h("s3cret", "Job Hook", "a"), body));
  }

  @Test void evictsOldest() {
    intake.receive(ok("a"), body);
    intake.receive(ok("b"), body);
    assertEquals(Status.DUPLICATE, intake.receive(ok("a"), body).status());
    assertEquals(Status.DUPLICATE, intake.receive(ok("b"), body).status());
    intake.receive(ok("c"), body); // evicts a
    assertEquals(Status.DUPLICATE, intake.receive(ok("b"), body).status());
    assertEquals(Status.DUPLICATE, intake.receive(ok("c"), body).status());
    assertEquals(Status.ACCEPTED, intake.receive(ok("a"), body).status()); // evicts b
    assertEquals(Status.DUPLICATE, intake.receive(ok("c"), body).status());
    assertEquals(Status.ACCEPTED, intake.receive(ok("b"), body).status());
  }

  @Test void refreshedEntryBecomesNewest() {
    intake.receive(ok("a"), body);
    clock.now = clock.now.plusSeconds(1);
    intake.receive(ok("b"), body);
    clock.now = clock.now.plusSeconds(9); // a expired, b not
    assertEquals(Status.ACCEPTED, intake.receive(ok("a"), body).status()); // a now newest
    intake.receive(ok("c"), body); // evicts b (oldest), not a
    assertEquals(Status.DUPLICATE, intake.receive(ok("a"), body).status());
    assertEquals(Status.DUPLICATE, intake.receive(ok("c"), body).status());
  }

  @Test void capacityOneKeepsLatest() {
    WebhookIntake i = new WebhookIntake("s3cret", 10, 1, ttl, clock);
    i.receive(ok("a"), body);
    assertEquals(Status.DUPLICATE, i.receive(ok("a"), body).status());
    i.receive(ok("b"), body);
    assertEquals(Status.DUPLICATE, i.receive(ok("b"), body).status());
  }

  @Test void constructorValidation() {
    Duration d = Duration.ofSeconds(1);
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake(null, 1, 1, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake(" ", 1, 1, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 0, 1, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 0, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, null, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, Duration.ZERO, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, Duration.ofSeconds(-1), clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, d, null));
    assertDoesNotThrow(() -> new WebhookIntake("s", 1, 1, Duration.ofNanos(1), clock));
  }

  @Test void concurrentSameUuidAcceptedOnce() throws Exception {
    int n = 16;
    ExecutorService ex = Executors.newFixedThreadPool(n);
    CyclicBarrier barrier = new CyclicBarrier(n);
    AtomicInteger accepted = new AtomicInteger();
    List<Future<?>> fs = new java.util.ArrayList<>();
    for (int k = 0; k < n; k++) {
      fs.add(ex.submit(() -> {
        barrier.await();
        if (intake.receive(ok("same"), body).status() == Status.ACCEPTED) accepted.incrementAndGet();
        return null;
      }));
    }
    for (Future<?> f : fs) f.get(10, TimeUnit.SECONDS);
    ex.shutdownNow();
    assertEquals(1, accepted.get());
  }
}
