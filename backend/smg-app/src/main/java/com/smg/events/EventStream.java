package com.smg.events;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE fan-out (DRD §11.2, §26.2). There is no in-memory fan-out: every subscriber has an outbox cursor and the
 * dispatcher polls the table, so events written by any pod reach this pod's subscribers, and a reconnect with
 * Last-Event-ID replays through the same code path. Processing never waits for a subscriber (AT-16).
 */
@Component
@EnableConfigurationProperties(EventProperties.class)
public class EventStream {
  private static final class Subscription {
    final String user;
    final long runId;
    final SseEmitter emitter;
    final AtomicBoolean busy = new AtomicBoolean();
    volatile Instant sendStarted; // null while no send is in progress
    long cursor;
    Instant lastSent;

    Subscription(String user, long runId, SseEmitter emitter, long cursor, Instant now) {
      this.user = user;
      this.runId = runId;
      this.emitter = emitter;
      this.cursor = cursor;
      this.lastSent = now;
    }
  }

  private final EventService events;
  private final EventProperties props;
  private final Clock clock;
  private final Executor sender;
  private final Set<Subscription> subscriptions = ConcurrentHashMap.newKeySet();

  @Autowired
  EventStream(EventService events, EventProperties props) {
    this(events, props, Clock.systemUTC(), Executors.newFixedThreadPool(props.sendThreads(), r -> {
      Thread t = new Thread(r, "smg-sse");
      t.setDaemon(true);
      return t;
    }));
  }

  /** {@code sender} runs the scheduled pumps; it is the only place a slow client can block. */
  EventStream(EventService events, EventProperties props, Clock clock, Executor sender) {
    this.events = events;
    this.props = props;
    this.clock = clock;
    this.sender = sender;
  }

  @PreDestroy
  void close() {
    if (sender instanceof ExecutorService pool) {
      pool.shutdownNow();
    }
  }

  /** Streams the run's events after {@code lastEventId}, or only new ones when it is null. */
  public SseEmitter subscribe(String user, long runId, Long lastEventId) {
    return subscribe(user, runId, lastEventId, new SseEmitter(props.timeout().toMillis()));
  }

  SseEmitter subscribe(String user, long runId, Long lastEventId, SseEmitter emitter) {
    long cursor = lastEventId != null ? lastEventId : events.lastId();
    Subscription sub = new Subscription(user, runId, emitter, cursor, clock.instant());
    synchronized (subscriptions) {
      if (subscriptions.stream().filter(s -> s.user.equals(user)).count() >= props.maxPerUser()) {
        throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many open event streams");
      }
      subscriptions.add(sub);
    }
    emitter.onCompletion(() -> subscriptions.remove(sub));
    emitter.onTimeout(emitter::complete);
    emitter.onError(e -> subscriptions.remove(sub));
    pump(sub);
    return emitter;
  }

  int subscribers() {
    return subscriptions.size();
  }

  /** Hands each idle subscriber to the sender pool and returns at once, so the scheduler thread never blocks. */
  @Scheduled(fixedDelayString = "${smg.events.poll-interval:PT1S}")
  public void dispatch() {
    Instant now = clock.instant();
    for (Subscription sub : subscriptions) {
      Instant started = sub.sendStarted;
      if (started != null && started.plus(props.sendTimeout()).compareTo(now) <= 0) {
        subscriptions.remove(sub); // the stuck pump keeps its busy flag, so nothing else queues behind it
        sender.execute(sub.emitter::complete);
      } else if (sub.busy.compareAndSet(false, true)) {
        sender.execute(() -> {
          try {
            pump(sub);
          } finally {
            sub.busy.set(false);
          }
        });
      }
    }
  }

  /** The subscription lock keeps the request thread and the scheduler from interleaving events. */
  private void pump(Subscription sub) {
    synchronized (sub) {
      try {
        List<ProgressEvent> page;
        do {
          page = events.after(sub.runId, sub.cursor, props.pageSize());
          for (ProgressEvent e : page) {
            send(sub, SseEmitter.event().id(String.valueOf(e.id())).name(e.type()).data(e.state()));
            sub.cursor = e.id();
            sub.lastSent = clock.instant();
          }
        } while (page.size() == props.pageSize());
        if (sub.lastSent.plus(props.heartbeat()).compareTo(clock.instant()) <= 0) {
          send(sub, SseEmitter.event().comment("heartbeat"));
          sub.lastSent = clock.instant();
        }
      } catch (IOException | IllegalStateException gone) {
        subscriptions.remove(sub);
        sub.emitter.complete();
      }
    }
  }

  private void send(Subscription sub, SseEmitter.SseEventBuilder event) throws IOException {
    sub.sendStarted = clock.instant();
    try {
      sub.emitter.send(event);
    } finally {
      sub.sendStarted = null;
    }
  }
}
