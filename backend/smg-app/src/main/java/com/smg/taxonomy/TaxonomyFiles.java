package com.smg.taxonomy;

import static com.smg.audit.AuditService.Category.CONFIG;
import static com.smg.audit.AuditService.Category.EXPORT;
import static com.smg.audit.AuditService.Outcome.FAILURE;
import static com.smg.audit.AuditService.Outcome.SUCCESS;

import com.smg.audit.AuditService;
import com.smg.taxonomy.TaxonomyExcel.Parsed;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Service;
import org.springframework.web.ErrorResponseException;

/**
 * Excel import and export (PR-F005). Import is all-or-nothing: the file is validated completely first, and only a clean
 * file creates a new DRAFT (in one transaction), so approved data cannot be touched. A rejected file is audited.
 */
@Service
class TaxonomyFiles {
  private static final int MAX_REPORTED = 200;

  private final TaxonomyService taxonomy;
  private final AuditService audit;

  TaxonomyFiles(TaxonomyService taxonomy, AuditService audit) {
    this.taxonomy = taxonomy;
    this.audit = audit;
  }

  long importFile(String name, InputStream in, String actor) throws IOException {
    Parsed parsed = TaxonomyExcel.parse(in);
    int count = parsed.errors().size();
    if (count > 0) {
      audit.record(CONFIG, "TAXONOMY_IMPORT_REJECTED", FAILURE, actor, "TAXONOMY", name, count + " row errors");
      ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY,
          "Import rejected, nothing was changed");
      problem.setProperty("errorCount", count);
      problem.setProperty("errors", parsed.errors().stream().limit(MAX_REPORTED).toList());
      throw new ErrorResponseException(HttpStatus.UNPROCESSABLE_ENTITY, problem, null);
    }
    return taxonomy.createDraft(name, parsed.model(), "TAXONOMY_IMPORTED", "workbook", actor);
  }

  byte[] export(long id, String actor) throws IOException {
    byte[] bytes = TaxonomyExcel.export(taxonomy.tree(id).model());
    audit.record(EXPORT, "TAXONOMY_EXPORTED", SUCCESS, actor, "TAXONOMY", String.valueOf(id), null);
    return bytes;
  }
}
