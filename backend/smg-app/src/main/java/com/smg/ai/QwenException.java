package com.smg.ai;

/**
 * Typed Qwen failure. The message is the kind and HTTP status only (0 when there was none): never a response body,
 * prompt or secret, so it is safe to log and to store as task_attempt.failure_reason.
 */
public class QwenException extends RuntimeException {
  /** {@code attemptStatus} is the task_attempt.status written for an issued request (NO_SLOT issues none). */
  public enum Kind {
    HTTP_RETRYABLE(true, "RETRYABLE_ERROR"),
    TIMEOUT(true, "TIMEOUT_UNCERTAIN"),
    IO_ERROR(true, "RETRYABLE_ERROR"),
    NO_SLOT(true, null),
    REJECTED(false, "REJECTED"),
    /** HTTP 400 whose body names the context: the request was too large for the model; never retried as is. */
    CONTEXT_LENGTH(false, "REJECTED"),
    REDIRECT(false, "REJECTED"),
    TLS(false, "REJECTED"),
    INVALID_RESPONSE(false, "REJECTED"),
    TRUNCATED(false, "TRUNCATED"),
    INTERRUPTED(false, "CANCELED");

    private final boolean retryable;
    private final String attemptStatus;

    Kind(boolean retryable, String attemptStatus) {
      this.retryable = retryable;
      this.attemptStatus = attemptStatus;
    }

    public boolean retryable() {
      return retryable;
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
