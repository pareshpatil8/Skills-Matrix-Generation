package com.smg.orchestration;

import java.util.Set;

/** What a run asks for. The caller computes the fingerprint (DRD §27.3); equal fingerprints are the same work and are shared. */
public record TaskSpec(String taskType, String fingerprint, int priority, Set<Long> dependsOn) {

  public TaskSpec {
    if (taskType.isBlank() || taskType.length() > 64 || fingerprint.isBlank() || fingerprint.length() > 128) {
      throw new IllegalArgumentException("task type must be 1-64 and fingerprint 1-128 characters");
    }
    dependsOn = Set.copyOf(dependsOn);
  }
}
