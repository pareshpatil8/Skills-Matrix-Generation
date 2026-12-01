package com.smg.evidence;

/** One validator step: null when the finding passes, otherwise its reason code. */
interface Check {
  String check(Finding f, Part p);
}
