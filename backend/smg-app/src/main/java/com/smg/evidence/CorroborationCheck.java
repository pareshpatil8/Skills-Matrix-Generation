package com.smg.evidence;

/**
 * Step 5: the claimed technology (or file category) is a deterministic fact of the cited file, and the typed validator
 * of the claim type confirms the claim in the diff (CR-03). An unknown claim type is unverifiable.
 */
final class CorroborationCheck implements Check {
  @Override
  public String check(Finding f, Part p) {
    if (!p.files().get(f.path()).facts().contains(f.technology())) {
      return "NOT_CORROBORATED";
    }
    ClaimValidators.ClaimValidator validator = ClaimValidators.REGISTRY.get(f.claimType());
    if (validator == null) {
      return "CLAIM_TYPE_UNKNOWN";
    }
    return validator.supports(f.path(), p.span(f), p.text()) ? null : "CLAIM_NOT_SUPPORTED";
  }
}
