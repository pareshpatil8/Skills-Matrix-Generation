package poc;

import static org.junit.jupiter.api.Assertions.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import poc.WebhookIntake.Status;

class HiddenAcceptanceTest {
  static final class MutClock extends Clock {
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId z) { return this; }
    public Instant instant() { return now; }
  }
  MutClock clock = new MutClock();
  WebhookIntake w(int max, int remember, Duration ttl) { return new WebhookIntake("s3cret", max, remember, ttl, clock); }
  WebhookIntake w() { return w(100, 10, Duration.ofMinutes(5)); }
  static Map<String,String> h(String tok, String ev, String id) {
    Map<String,String> m = new HashMap<>();
    if (tok != null) m.put("X-Gitlab-Token", tok);
    if (ev != null) m.put("X-Gitlab-Event", ev);
    if (id != null) m.put("X-Gitlab-Event-UUID", id);
    return m;
  }
  static final byte[] B = "{}".getBytes();

  @Test void nullsInvalid() {
    assertEquals(new WebhookIntake.Result(Status.REJECTED_INVALID, null, null), w().receive(null, B));
    assertEquals(Status.REJECTED_INVALID, w().receive(h("s3cret","Push Hook","u"), null).status());
  }
  @Test void sizeBeforeAuthAndBoundary() {
    WebhookIntake x = w(2, 10, Duration.ofMinutes(5));
    assertEquals(new WebhookIntake.Result(Status.REJECTED_TOO_LARGE, null, null), x.receive(h("bad","Nope",null), new byte[3]));
    assertEquals(Status.ACCEPTED, x.receive(h("s3cret","Push Hook","u1"), new byte[2]).status());
  }
  @Test void auth() {
    assertEquals(new WebhookIntake.Result(Status.REJECTED_UNAUTHENTICATED, null, null), w().receive(h(null,"Push Hook","u"), B));
    assertEquals(Status.REJECTED_UNAUTHENTICATED, w().receive(h("  ","Push Hook","u"), B).status());
    assertEquals(Status.REJECTED_UNAUTHENTICATED, w().receive(h("s3cre","Push Hook","u"), B).status());
    assertEquals(Status.REJECTED_UNAUTHENTICATED, w().receive(h("s3cretX","Push Hook","u"), B).status());
    assertEquals(Status.REJECTED_UNAUTHENTICATED, w().receive(h("S3CRET","Push Hook","u"), B).status());
  }
  @Test void eventBeforeUuid() {
    assertEquals(new WebhookIntake.Result(Status.REJECTED_UNSUPPORTED_EVENT, null, null), w().receive(h("s3cret","push hook",null), B));
    assertEquals(Status.REJECTED_UNSUPPORTED_EVENT, w().receive(h("s3cret",null,"u"), B).status());
    assertEquals(Status.REJECTED_UNSUPPORTED_EVENT, w().receive(h("s3cret","Issue Hook","u"), B).status());
  }
  @Test void allEvents() {
    WebhookIntake x = w();
    int i = 0;
    for (String e : List.of("Push Hook","Tag Push Hook","Merge Request Hook","Note Hook","Pipeline Hook","Job Hook","System Hook"))
      assertEquals(new WebhookIntake.Result(Status.ACCEPTED, e, "u" + i), x.receive(h("s3cret", e, "u" + i++), B));
  }
  @Test void uuidRequired() {
    assertEquals(new WebhookIntake.Result(Status.REJECTED_INVALID, null, null), w().receive(h("s3cret","Push Hook",null), B));
    assertEquals(Status.REJECTED_INVALID, w().receive(h("s3cret","Push Hook"," "), B).status());
  }
  @Test void caseInsensitiveNames() {
    Map<String,String> m = Map.of("x-gitlab-token","s3cret","X-GITLAB-EVENT","Note Hook","x-GitLab-event-uuid","abc");
    assertEquals(new WebhookIntake.Result(Status.ACCEPTED, "Note Hook", "abc"), w().receive(m, B));
  }
  @Test void dedupeTtlBoundaryAndRefresh() {
    WebhookIntake x = w();
    assertEquals(Status.ACCEPTED, x.receive(h("s3cret","Push Hook","u"), B).status());
    clock.now = clock.now.plus(Duration.ofMinutes(5)).minusNanos(1);
    assertEquals(new WebhookIntake.Result(Status.DUPLICATE, "Push Hook", "u"), x.receive(h("s3cret","Push Hook","u"), B));
    clock.now = clock.now.plusNanos(1); // exactly remembered + ttl -> not less -> accepted again
    assertEquals(Status.ACCEPTED, x.receive(h("s3cret","Push Hook","u"), B).status());
    clock.now = clock.now.plus(Duration.ofMinutes(4));
    assertEquals(Status.DUPLICATE, x.receive(h("s3cret","Push Hook","u"), B).status());
  }
  @Test void evictsOldest() {
    WebhookIntake x = w(100, 2, Duration.ofHours(1));
    x.receive(h("s3cret","Push Hook","a"), B);
    x.receive(h("s3cret","Push Hook","b"), B);
    x.receive(h("s3cret","Push Hook","c"), B);
    assertEquals(Status.DUPLICATE, x.receive(h("s3cret","Push Hook","b"), B).status());
    assertEquals(Status.DUPLICATE, x.receive(h("s3cret","Push Hook","c"), B).status());
    assertEquals(Status.ACCEPTED, x.receive(h("s3cret","Push Hook","a"), B).status());
  }
  @Test void ctor() {
    Duration d = Duration.ofSeconds(1);
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake(null, 1, 1, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake(" ", 1, 1, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 0, 1, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 0, d, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, null, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, Duration.ZERO, clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, Duration.ofSeconds(-1), clock));
    assertThrows(IllegalArgumentException.class, () -> new WebhookIntake("s", 1, 1, d, null));
    assertDoesNotThrow(() -> new WebhookIntake("s", 1, 1, d, clock));
  }
  @Test void concurrentSameUuidOneAccepted() throws Exception {
    for (int round = 0; round < 50; round++) {
      WebhookIntake x = w(100, 1000, Duration.ofHours(1));
      int n = 16; ExecutorService ex = Executors.newFixedThreadPool(n);
      CountDownLatch go = new CountDownLatch(1); AtomicInteger acc = new AtomicInteger();
      List<Future<?>> fs = new ArrayList<>();
      for (int i = 0; i < n; i++) fs.add(ex.submit(() -> { go.await(); if (x.receive(h("s3cret","Push Hook","same"), B).status() == Status.ACCEPTED) acc.incrementAndGet(); return null; }));
      go.countDown(); for (Future<?> f : fs) f.get(); ex.shutdown();
      assertEquals(1, acc.get());
    }
  }
}
