package com.smg.ai;

/**
 * Typed Qwen failure. The message is the kind and HTTP status only (0 when there was none): never a response body,
 * prompt or secret, so it is safe to log and to store as task_attempt.failure_reason.
 */
public class QwenException extends RuntimeException {
  /** {@code attemptStatus} is the task_attempt.status written for an issued request (NO_SLOT issues none). */
  public enum Kind {
    // retryable: retried inside one chat() and counted by the breaker. defers: the task waits (capped backoff).
    HTTP_RETRYABLE(true, true, "RETRYABLE_ERROR"),
    TIMEOUT(true, true, "TIMEOUT_UNCERTAIN"),
    IO_ERROR(true, true, "RETRYABLE_ERROR"),
    NO_SLOT(true, true, null),
    REJECTED(false, true, "REJECTED"),
    /** HTTP 400 whose body names the context: the request was too large for the model; never retried as is. */
    CONTEXT_LENGTH(false, false, "REJECTED"),
    REDIRECT(false, true, "REJECTED"),
    TLS(false, true, "REJECTED"),
    INVALID_RESPONSE(false, true, "REJECTED"),
    TRUNCATED(false, false, "TRUNCATED"),
    INTERRUPTED(false, false, "CANCELED");

    private final boolean retryable;
    private final boolean defers;
    private final String attemptStatus;

    Kind(boolean retryable, boolean defers, String attemptStatus) {
      this.retryable = retryable;
      this.defers = defers;
      this.attemptStatus = attemptStatus;
    }

    public boolean retryable() {
      return retryable;
    }

    /** True when the task waits and tries again (outage or bad response); false: split, limitation or cancel. */
    public boolean defers() {
      return defers;
    }

    String attemptStatus() {
      return attemptStatus;
    }
  }

  private final transient Kind kind;

  QwenException(Kind kind, int status) {
    super(kind + " " + status, null, false, false);
    this.kind = kind;
  }

  public Kind kind() {
    return kind;
  }
}
