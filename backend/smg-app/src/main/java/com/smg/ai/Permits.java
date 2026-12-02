package com.smg.ai;

import com.smg.ai.QwenException.Kind;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Bounded wait for a local concurrency permit; failure is the retryable NO_SLOT. */
interface Permits {
  static void acquire(Semaphore permits, Duration wait) {
    try {
      if (!permits.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new QwenException(Kind.NO_SLOT, 0);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new QwenException(Kind.INTERRUPTED, 0);
    }
  }
}
