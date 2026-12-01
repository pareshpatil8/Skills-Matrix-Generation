package com.smg.taxonomy;

import com.smg.taxonomy.Taxonomy.Comp;
import com.smg.taxonomy.Taxonomy.Ind;
import com.smg.taxonomy.Taxonomy.Target;
import com.smg.taxonomy.Taxonomy.Tech;
import com.smg.taxonomy.Taxonomy.Tree;
import com.smg.taxonomy.Taxonomy.Version;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Taxonomy API (PR-F004/F005/F041): reads for anyone who may see assessments or maintain the methodology, edits and
 * import need MANAGE_TAXONOMY (DRAFT only, enforced in the service), activation needs APPROVE_METHODOLOGY.
 */
@RestController
@RequestMapping("/api/v1/taxonomy")
class TaxonomyController {
  private static final String READ = "hasAnyAuthority('MANAGE_TAXONOMY', 'APPROVE_METHODOLOGY', 'VIEW_ASSESSMENTS')";
  private static final String MANAGE = "hasAuthority('MANAGE_TAXONOMY')";
  private static final String BASE = "/api/v1/taxonomy/versions/";
  private static final MediaType XLSX = MediaType.parseMediaType(
      "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

  record Named(@NotBlank @Size(max = 200) String name) {}

  record IndicatorText(@NotBlank @Size(max = 200) String name, @Size(max = 1000) String description) {}

  private final TaxonomyService taxonomy;
  private final TaxonomyFiles files;

  TaxonomyController(TaxonomyService taxonomy, TaxonomyFiles files) {
    this.taxonomy = taxonomy;
    this.files = files;
  }

  @GetMapping("/versions")
  @PreAuthorize(READ)
  List<Version> versions() {
    return taxonomy.versions();
  }

  @GetMapping("/versions/{id}")
  @PreAuthorize(READ)
  Tree tree(@PathVariable("id") long id) {
    return taxonomy.tree(id);
  }

  @GetMapping("/active")
  @PreAuthorize(READ)
  Tree active() {
    return taxonomy.active();
  }

  @PostMapping("/versions/clone")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> cloneActive(@Valid @RequestBody Named body, Authentication auth) {
    return created(taxonomy.cloneActive(body.name(), auth.getName()));
  }

  @PostMapping("/versions/{id}/activate")
  @PreAuthorize("hasAuthority('APPROVE_METHODOLOGY')")
  ResponseEntity<Void> activate(@PathVariable("id") long id, Authentication auth) {
    taxonomy.activate(id, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping(value = "/versions/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> importFile(@RequestParam("name") String name, @RequestParam("file") MultipartFile file,
      Authentication auth) throws IOException {
    return created(files.importFile(name, file.getInputStream(), auth.getName()));
  }

  @GetMapping("/versions/{id}/export")
  @PreAuthorize(READ)
  ResponseEntity<byte[]> export(@PathVariable("id") long id, Authentication auth) throws IOException {
    return ResponseEntity.ok().contentType(XLSX)
        .header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename("taxonomy-" + id + ".xlsx").build().toString())
        .body(files.export(id, auth.getName()));
  }

  // ---- DRAFT edits ---------------------------------------------------------------------------------------------

  @PostMapping("/versions/{id}/technologies")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> addTechnology(@PathVariable("id") long id, @Valid @RequestBody Tech body, Authentication auth) {
    taxonomy.addTechnology(id, body, auth.getName());
    return ResponseEntity.created(URI.create(BASE + id + "/technologies/" + body.code())).build();
  }

  @PutMapping("/versions/{id}/technologies/{code}")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> renameTechnology(@PathVariable("id") long id, @PathVariable("code") String code,
      @Valid @RequestBody Named body, Authentication auth) {
    taxonomy.renameTechnology(id, code, body.name(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/versions/{id}/technologies/{code}")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> deleteTechnology(@PathVariable("id") long id, @PathVariable("code") String code,
      Authentication auth) {
    taxonomy.deleteTechnology(id, code, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/versions/{id}/competencies")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> addCompetency(@PathVariable("id") long id, @Valid @RequestBody Comp body, Authentication auth) {
    taxonomy.addCompetency(id, body, auth.getName());
    return ResponseEntity.created(URI.create(BASE + id + "/competencies/" + body.code())).build();
  }

  @PutMapping("/versions/{id}/competencies/{code}")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> renameCompetency(@PathVariable("id") long id, @PathVariable("code") String code,
      @Valid @RequestBody Named body, Authentication auth) {
    taxonomy.renameCompetency(id, code, body.name(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/versions/{id}/competencies/{code}")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> deleteCompetency(@PathVariable("id") long id, @PathVariable("code") String code,
      Authentication auth) {
    taxonomy.deleteCompetency(id, code, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/versions/{id}/indicators")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> addIndicator(@PathVariable("id") long id, @Valid @RequestBody Ind body, Authentication auth) {
    taxonomy.addIndicator(id, body, auth.getName());
    return ResponseEntity.created(URI.create(BASE + id + "/indicators/" + body.competencyCode() + "/" + body.code()))
        .build();
  }

  @PutMapping("/versions/{id}/indicators/{competency}/{code}")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> updateIndicator(@PathVariable("id") long id, @PathVariable("competency") String competency,
      @PathVariable("code") String code, @Valid @RequestBody IndicatorText body, Authentication auth) {
    taxonomy.updateIndicator(id, competency, code, body.name(), body.description(), auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/versions/{id}/indicators/{competency}/{code}")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> deleteIndicator(@PathVariable("id") long id, @PathVariable("competency") String competency,
      @PathVariable("code") String code, Authentication auth) {
    taxonomy.deleteIndicator(id, competency, code, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/versions/{id}/role-targets")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> setTarget(@PathVariable("id") long id, @Valid @RequestBody Target body, Authentication auth) {
    taxonomy.setTarget(id, body, auth.getName());
    return ResponseEntity.noContent().build();
  }

  @DeleteMapping("/versions/{id}/role-targets/{role}/{competency}")
  @PreAuthorize(MANAGE)
  ResponseEntity<Void> deleteTarget(@PathVariable("id") long id, @PathVariable("role") String role,
      @PathVariable("competency") String competency, Authentication auth) {
    taxonomy.deleteTarget(id, role, competency, auth.getName());
    return ResponseEntity.noContent().build();
  }

  private static ResponseEntity<Void> created(long id) {
    return ResponseEntity.created(URI.create(BASE + id)).build();
  }
}
