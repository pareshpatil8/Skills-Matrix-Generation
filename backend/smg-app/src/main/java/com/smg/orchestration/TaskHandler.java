package com.smg.orchestration;

/**
 * Runs one task type. A handler is a Spring bean. {@link #run} owns the task lifecycle: start, heartbeat and checkpoint
 * as needed, then complete or fail. An exception that escapes is recorded by the worker as a retryable failure.
 */
public interface TaskHandler {
  String taskType();

  void run(Lease lease);
}
