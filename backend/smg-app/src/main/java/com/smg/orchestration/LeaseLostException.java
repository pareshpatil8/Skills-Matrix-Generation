package com.smg.orchestration;

/** The caller no longer holds the task's lease (other worker, stale attempt, or expired): stop work on it. */
public class LeaseLostException extends RuntimeException {
  LeaseLostException(Lease lease) {
    super("worker " + lease.workerId() + " no longer holds task " + lease.taskId() + " attempt " + lease.attempt());
  }
}
