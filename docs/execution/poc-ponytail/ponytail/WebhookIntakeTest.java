package poc;

import static org.junit.jupiter.api.Assertions.*;
import static poc.WebhookIntake.Status.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import poc.WebhookIntake.Result;

class WebhookIntakeTest {
  static final class MutableClock extends Clock {
    Instant now = Instant.parse("2025-01-01T00:00:00Z");
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId z) { return this; }
    public Instant instant() { return now; }
  }

  final MutableClock clock = new MutableClock();
  final WebhookIntake in = new WebhookIntake("s3", 10, 2, Duration.ofSeconds(10), clock);

  static Map<String, String> h(String token, String event, String uuid) {
    Map<String, String> m = new HashMap<>();
    if (token != null) m.put("X-Gitlab-Token", token);
    if (event != null) m.put("X-Gitlab-Event", event);
    if (uuid != null) m.put("X-Gitlab-Event-UUID", uuid);
    return m;
  }

  Result rx(String uuid) { return in.receive(h("s3", "Push Hook", uuid), new byte[0]); }

  @Test void invalidConstructorArgs() {
    Duration t = Duration.ofSeconds(1);
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake(null, 1, 1, t, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake(" ", 1, 1, t, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 0, 1, t, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 0, t, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, null, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, Duration.ZERO, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, Duration.ofSeconds(-1), clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, t, null));
    assertDoesNotThrow(() -> new WebhookIntake("s", 1, 1, t, clock));
  }

  @Test void nullInputs() {
    assertEquals(new Result(REJECTED_INVALID, null, null), in.receive(null, new byte[0]));
    assertEquals(new Result(REJECTED_INVALID, null, null), in.receive(h("s3", "Push Hook", "u"), null));
  }

  @Test void bodySizeBoundary() {
    assertEquals(ACCEPTED, in.receive(h("s3", "Push Hook", "a"), new byte[10]).status());
    assertEquals(new Result(REJECTED_TOO_LARGE, null, null), in.receive(h("s3", "Push Hook", "b"), new byte[11]));
    // size is checked before auth
    assertEquals(REJECTED_TOO_LARGE, in.receive(h("bad", "Push Hook", "b"), new byte[11]).status());
  }

  @Test void authentication() {
    for (String bad : new String[] {null, "", "  ", "wrong", "s3x", "S3"}) {
      assertEquals(new Result(REJECTED_UNAUTHENTICATED, null, null),
          in.receive(h(bad, "Push Hook", "u"), new byte[0]), String.valueOf(bad));
    }
    // auth is checked before event type
    assertEquals(REJECTED_UNAUTHENTICATED, in.receive(h("bad", "Nope", null), new byte[0]).status());
  }

  @Test void eventTypes() {
    for (String t : List.of("Push Hook", "Tag Push Hook", "Merge Request Hook", "Note Hook",
        "Pipeline Hook", "Job Hook", "System Hook")) {
      assertEquals(new Result(ACCEPTED, t, t), in.receive(h("s3", t, t), new byte[0]));
    }
    for (String bad : new String[] {null, "", "push hook", "Issue Hook"}) {
      assertEquals(new Result(REJECTED_UNSUPPORTED_EVENT, null, null),
          in.receive(h("s3", bad, "u"), new byte[0]));
    }
    // event type is checked before uuid
    assertEquals(REJECTED_UNSUPPORTED_EVENT, in.receive(h("s3", "x", null), new byte[0]).status());
  }

  @Test void missingUuid() {
    for (String bad : new String[] {null, "", " "}) {
      assertEquals(new Result(REJECTED_INVALID, null, null), in.receive(h("s3", "Push Hook", bad), new byte[0]));
    }
  }

  @Test void nullHeaderValueIsMissing() {
    Map<String, String> m = h("s3", "Push Hook", null);
    m.put("X-Gitlab-Event-UUID", null);
    assertEquals(REJECTED_INVALID, in.receive(m, new byte[0]).status());
  }

  @Test void headerNamesCaseInsensitive() {
    Map<String, String> m = new HashMap<>();
    m.put(null, "ignored");
    m.put("x-gitlab-token", "s3");
    m.put("X-GITLAB-EVENT", "Job Hook");
    m.put("x-gitlab-event-uuid", "u");
    assertEquals(new Result(ACCEPTED, "Job Hook", "u"), in.receive(m, new byte[0]));
  }

  @Test void duplicatesAndTtl() {
    assertEquals(new Result(ACCEPTED, "Push Hook", "u"), rx("u"));
    clock.now = clock.now.plusSeconds(9);
    assertEquals(new Result(DUPLICATE, "Push Hook", "u"), rx("u"));
    clock.now = clock.now.plusSeconds(1); // exactly ttl: expired
    assertEquals(ACCEPTED, rx("u").status());
    clock.now = clock.now.plusSeconds(9); // time was refreshed
    assertEquals(DUPLICATE, rx("u").status());
  }

  @Test void evictsOldest() {
    rx("a"); rx("b");
    assertEquals(DUPLICATE, rx("b").status());
    assertEquals(DUPLICATE, rx("a").status());
    rx("c"); // evicts a
    assertEquals(DUPLICATE, rx("b").status());
    assertEquals(DUPLICATE, rx("c").status());
    assertEquals(ACCEPTED, rx("a").status()); // evicts b
    assertEquals(ACCEPTED, rx("b").status());
  }

  @Test void refreshedUuidIsNewest() {
    rx("a"); rx("b");
    clock.now = clock.now.plusSeconds(10);
    assertEquals(ACCEPTED, rx("a").status()); // a refreshed, now newest
    rx("c"); // must evict b, not a
    assertEquals(DUPLICATE, rx("a").status());
  }

  @Test void concurrentSameUuidAcceptedOnce() throws Exception {
    int n = 16;
    ExecutorService ex = Executors.newFixedThreadPool(n);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger accepted = new AtomicInteger();
    List<Future<?>> fs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      fs.add(ex.submit(() -> {
        go.await();
        if (rx("same").status() == ACCEPTED) accepted.incrementAndGet();
        return null;
      }));
    }
    go.countDown();
    for (Future<?> f : fs) f.get();
    ex.shutdown();
    assertEquals(1, accepted.get());
  }
}
