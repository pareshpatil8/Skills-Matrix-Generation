package com.smg.assessment;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.Set;

/**
 * Scope of a profile version or an ad hoc run (PR-F003, F007, F009). Groups are GitLab path prefixes; empty
 * {@code projects} and {@code groups} mean every ACTIVE project, empty {@code developers} every ACTIVE developer.
 * Window: {@code months} (6, 12, 24), or a custom {@code from} (and optional {@code to}), or neither for all history.
 * {@code scheduled} profiles get a SCHEDULED_DELTA run on every scheduler tick.
 */
public record Selectors(@Size(max = 100) Set<@NotBlank @Size(max = 255) String> groups,
    @Size(max = 1000) Set<@NotNull @Positive Long> projects, @Size(max = 5000) Set<@NotNull @Positive Long> developers,
    @Size(max = 1000) Set<@NotNull @Positive Long> excludeProjects,
    @Size(max = 5000) Set<@NotNull @Positive Long> excludeDevelopers, Integer months, OffsetDateTime from,
    OffsetDateTime to, Boolean scheduled) {

  public Selectors {
    groups = groups == null ? Set.of() : Set.copyOf(groups);
    projects = projects == null ? Set.of() : Set.copyOf(projects);
    developers = developers == null ? Set.of() : Set.copyOf(developers);
    excludeProjects = excludeProjects == null ? Set.of() : Set.copyOf(excludeProjects);
    excludeDevelopers = excludeDevelopers == null ? Set.of() : Set.copyOf(excludeDevelopers);
    scheduled = Boolean.TRUE.equals(scheduled);
    if (months != null && (from != null || !Set.of(6, 12, 24).contains(months))) {
      throw new IllegalArgumentException("window is 6, 12 or 24 months, a custom range or all history");
    }
    if (to != null && (from == null || !from.isBefore(to))) {
      throw new IllegalArgumentException("a custom range needs from before to");
    }
  }

  /** Stable window identity for the scope key: relative windows stay equal from run to run. */
  String windowSpec() {
    return months != null ? "M" + months
        : from == null ? "ALL" : "C" + from.toInstant() + "/" + (to == null ? "open" : to.toInstant());
  }

  OffsetDateTime windowFrom(OffsetDateTime cutoff) {
    return months != null ? cutoff.minusMonths(months) : from;
  }
}
