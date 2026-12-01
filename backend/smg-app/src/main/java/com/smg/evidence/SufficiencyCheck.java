package com.smg.evidence;

/** Step 6: at least a two-line span and a described action of at least 20 characters. */
final class SufficiencyCheck implements Check {
  static final int MIN_ACTION_CHARS = 20;

  @Override
  public String check(Finding f, Part p) {
    return f.lineTo() == f.lineFrom() || f.action().strip().length() < MIN_ACTION_CHARS ? "INSUFFICIENT" : null;
  }
}
