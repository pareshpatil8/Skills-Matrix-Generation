package com.smg.orchestration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Worker pool: each thread loops claim, handler by task type, while a shared timer heartbeats the held lease. Claiming
 * pauses while {@link Throttle} says so. Stop claims nothing new, waits for in-flight tasks up to the shutdown
 * timeout, then interrupts them; an interrupted task keeps its last checkpoint and its lease expires into recovery.
 */
@Component
@ConditionalOnProperty(name = "smg.worker.enabled", havingValue = "true", matchIfMissing = true)
public class TaskWorkers implements SmartLifecycle {
  private static final Logger LOG = LoggerFactory.getLogger(TaskWorkers.class);

  private final TaskEngine engine;
  private final Map<String, TaskHandler> handlers = new HashMap<>();
  private final Throttle throttle;
  private final WorkerProperties props;
  private final String nodeId;
  private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "smg-heartbeat");
    t.setDaemon(true);
    return t;
  });
  private volatile CountDownLatch stopped = new CountDownLatch(1);
  private volatile ExecutorService pool;

  @Autowired
  TaskWorkers(TaskEngine engine, List<TaskHandler> handlers, Throttle throttle, WorkerProperties props) {
    this(engine, handlers, throttle, props, OrchestrationConfig.NODE_ID);
  }

  TaskWorkers(TaskEngine engine, List<TaskHandler> handlers, Throttle throttle, WorkerProperties props, String nodeId) {
    this.engine = engine;
    for (TaskHandler h : handlers) {
      if (this.handlers.putIfAbsent(h.taskType(), h) != null) {
        throw new IllegalStateException("two handlers for task type " + h.taskType());
      }
    }
    this.throttle = throttle;
    this.props = props;
    this.nodeId = nodeId;
  }

  @Override
  public synchronized void start() {
    if (pool != null) {
      return;
    }
    stopped = new CountDownLatch(1);
    AtomicInteger n = new AtomicInteger();
    ExecutorService threads = Executors.newFixedThreadPool(props.workers(), r -> new Thread(r, "smg-worker-" + nodeId + "-" + n.incrementAndGet()));
    for (int i = 1; i <= props.workers(); i++) {
      String workerId = nodeId + "-w" + i;
      threads.execute(() -> loop(workerId));
    }
    pool = threads;
  }

  @Override
  public synchronized void stop() {
    if (pool == null) {
      return;
    }
    stopped.countDown();
    pool.shutdown();
    try {
      if (!pool.awaitTermination(props.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
        pool.shutdownNow();
      }
    } catch (InterruptedException e) {
      pool.shutdownNow();
      Thread.currentThread().interrupt();
    }
    pool = null;
  }

  @Override
  public boolean isRunning() {
    return pool != null;
  }

  private void loop(String workerId) {
    while (stopped.getCount() > 0) {
      boolean worked = false;
      try {
        worked = runOnce(workerId);
      } catch (RuntimeException e) {
        LOG.error("worker {} failed to claim; backing off", workerId, e);
      }
      if (!worked && idle()) {
        return;
      }
    }
  }

  /** True when stopped (or interrupted) while waiting. */
  private boolean idle() {
    try {
      return stopped.await(props.idlePoll().toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      return true; // the worker thread ends right here, so the interrupt status has no later reader
    }
  }

  /** One claim attempt; true when a task was claimed and handled. */
  boolean runOnce(String workerId) {
    if (throttle.check().throttled()) {
      return false;
    }
    Optional<Lease> lease = engine.claimNext(workerId, props.leaseDuration());
    lease.ifPresent(this::process);
    return lease.isPresent();
  }

  private void process(Lease lease) {
    TaskHandler handler = handlers.get(lease.taskType());
    if (handler == null) {
      settle(lease, "no handler for task type " + lease.taskType(), false);
      return;
    }
    long every = props.leaseDuration().toMillis() / 3;
    Attempt attempt = new Attempt(Thread.currentThread());
    ScheduledFuture<?> beat =
        heartbeats.scheduleAtFixedRate(() -> heartbeat(lease, attempt), every, every, TimeUnit.MILLISECONDS);
    try {
      handler.run(lease);
    } catch (RuntimeException e) {
      if (!attempt.lost()) {
        settle(lease, e.toString(), true);
      }
    } finally {
      beat.cancel(false);
      attempt.finish();
    }
  }

  /** The handler's thread, interrupted when the lease is lost; the interrupt never outlives the attempt. */
  static final class Attempt {
    private final Thread handler;
    private boolean lost;
    private boolean finished;

    Attempt(Thread handler) {
      this.handler = handler;
    }

    synchronized void leaseLost() {
      lost = true;
      if (!finished) {
        handler.interrupt();
      }
    }

    synchronized boolean lost() {
      return lost;
    }

    /** Called on the handler thread: clears a late interrupt so the worker loop is not affected. */
    synchronized void finish() {
      finished = true;
      Thread.interrupted();
    }
  }

  private void heartbeat(Lease lease, Attempt attempt) {
    try {
      engine.heartbeat(lease);
    } catch (LeaseLostException e) {
      LOG.warn("lease of task {} lost; interrupting its handler", lease.taskId());
      attempt.leaseLost();
    } catch (RuntimeException e) {
      LOG.warn("heartbeat for task {} failed", lease.taskId(), e);
    }
  }

  /** A handler may already have completed or failed the task; the lost lease then says there is nothing left to do. */
  private void settle(Lease lease, String error, boolean retryable) {
    try {
      engine.fail(lease, error, retryable);
    } catch (LeaseLostException e) {
      LOG.warn("task {} already settled or lease lost: {}", lease.taskId(), error);
    }
  }
}
