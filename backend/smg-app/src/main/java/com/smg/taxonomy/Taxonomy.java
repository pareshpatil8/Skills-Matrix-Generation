package com.smg.taxonomy;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Taxonomy data shapes (PR-F004). Nodes are addressed by code, unique within a version, so the same records serve the
 * REST bodies, the Excel sheets and clone.
 */
public interface Taxonomy {
  String CODE = "[A-Z0-9][A-Z0-9_]{0,63}";

  enum Status { DRAFT, ACTIVE, RETIRED }

  record Tech(@NotBlank @Pattern(regexp = CODE) String code, @NotBlank @Size(max = 200) String name) {}

  record Comp(@NotBlank @Pattern(regexp = CODE) String technologyCode, @NotBlank @Pattern(regexp = CODE) String code,
      @NotBlank @Size(max = 200) String name) {}

  record Ind(@NotBlank @Pattern(regexp = CODE) String competencyCode, @NotBlank @Pattern(regexp = CODE) String code,
      @NotBlank @Size(max = 200) String name, @Size(max = 1000) String description) {}

  /** Expected level (0-10) of a role for a competency. */
  record Target(@NotBlank @Pattern(regexp = CODE) String roleCode, @NotBlank @Pattern(regexp = CODE) String competencyCode,
      @NotNull @Min(0) @Max(10) Integer targetLevel) {}

  record Model(List<Tech> technologies, List<Comp> competencies, List<Ind> indicators, List<Target> roleTargets) {}

  record Version(long id, String name, Status status, boolean experimental, String approvedBy,
      OffsetDateTime activatedAt) {}

  record Tree(Version version, Model model) {}
}
