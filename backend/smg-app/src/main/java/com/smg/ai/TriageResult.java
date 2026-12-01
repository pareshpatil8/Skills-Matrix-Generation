package com.smg.ai;

/**
 * The only output of fallback triage. It holds enums only, so it cannot carry model text, a claim, a level or evidence:
 * a TRIAGE_ONLY fallback cannot create a competency claim by construction.
 */
public record TriageResult(TriageVerdict verdict, Source source) {
  public enum Source { PRIMARY, FALLBACK }
}
