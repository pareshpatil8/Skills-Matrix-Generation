package com.smg.ingest.gitlab;

/** A failed GitLab read. The message is the kind and HTTP status only: never a URL, body or token. */
class GitLabException extends RuntimeException {
  enum Kind {
    NOT_CONFIGURED(false), TIMEOUT(true), TLS_ERROR(false), UNREACHABLE(true), INTERRUPTED(true), AUTH(false),
    FORBIDDEN(false), NOT_FOUND(false), REDIRECT(false), RATE_LIMITED(true), HTTP_ERROR(false), BAD_RESPONSE(false),
    UNSUPPORTED_VERSION(false);

    final boolean retryable;

    Kind(boolean retryable) {
      this.retryable = retryable;
    }
  }

  final transient Kind kind;
  final int status;

  GitLabException(Kind kind, int status) {
    this(kind, status, "");
  }

  /** {@code detail} must be built from numbers we parsed, never from response text. */
  GitLabException(Kind kind, int status, String detail) {
    super(kind + " " + status + detail, null, false, false);
    this.kind = kind;
    this.status = status;
  }

  /** Server errors (5xx) are transient; other HTTP errors are not. */
  boolean retryable() {
    return kind.retryable || status >= 500;
  }

  /** 403/404: the project hides this data from the token (coverage gap), the run goes on. */
  boolean denied() {
    return kind == Kind.FORBIDDEN || kind == Kind.NOT_FOUND;
  }
}
