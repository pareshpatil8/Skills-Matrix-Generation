package com.smg.ai;

import java.time.Duration;

/** Waits between retries and slot polls; replaceable in tests. An interrupt ends the call as INTERRUPTED. */
interface Sleeper {
  Sleeper REAL = d -> {
    try {
      Thread.sleep(d);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new QwenException(QwenException.Kind.INTERRUPTED, 0);
    }
  };

  void sleep(Duration d);
}
