package com.smg.ingest.gitlab;

/** A failed temporary git retrieval. The message is a fixed reason: never a URL, git output or token. */
class GitFetchException extends RuntimeException {
  final boolean retryable;

  GitFetchException(String reason, boolean retryable) {
    super(reason, null, false, false);
    this.retryable = retryable;
  }
}
