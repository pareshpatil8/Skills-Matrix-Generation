package com.smg.ingest.sonar;

/** Category only: no URL, token or response text is carried (they could reach logs and audit). */
final class SonarException extends RuntimeException {
  enum Category { AUTH, NOT_FOUND, RATE_LIMITED, HTTP_ERROR, TIMEOUT, UNREACHABLE, BAD_RESPONSE }

  private final transient Category category;

  SonarException(Category category) {
    super(category.name(), null, false, false);
    this.category = category;
  }

  Category category() {
    return category;
  }

  /** Permission or absence is a legitimate "no evidence"; anything else is a failed collection. */
  boolean unavailable() {
    return category == Category.AUTH || category == Category.NOT_FOUND;
  }
}
