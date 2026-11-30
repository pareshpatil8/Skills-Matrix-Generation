package com.smg.ai;

/** The Qwen circuit breaker is OPEN: the call failed fast without a request. T18 routes CPU fallback on this. */
public class PrimaryUnavailable extends RuntimeException {
  PrimaryUnavailable() {
    super("Qwen circuit breaker is open", null, false, false);
  }
}
