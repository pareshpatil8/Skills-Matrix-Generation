package com.smg.taxonomy;

import com.smg.taxonomy.Taxonomy.Comp;
import com.smg.taxonomy.Taxonomy.Ind;
import com.smg.taxonomy.Taxonomy.Model;
import com.smg.taxonomy.Taxonomy.Target;
import com.smg.taxonomy.Taxonomy.Tech;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/**
 * Taxonomy workbook (PR-F005). Import validates every row and reports all problems with sheet, row and column; the
 * caller applies the model only when there are none. Cells that spreadsheet software could run as a formula (leading
 * = + - @ tab or CR, or a real formula) are rejected on import and escaped with a leading apostrophe on export
 * (threat row 25).
 */
interface TaxonomyExcel {
  enum Kind {
    UNREADABLE_FILE, MISSING_SHEET, BAD_HEADER, TOO_MANY_ROWS, MISSING_FIELD, INVALID_CODE, TOO_LONG, FORMULA_INJECTION,
    DUPLICATE, UNKNOWN_PARENT, CONFLICTING_PARENT, INVALID_LEVEL
  }

  /** Row 0 = the file or sheet as a whole; the offending value is never echoed. */
  record RowError(String sheet, int row, String column, Kind kind) {}

  record Parsed(Model model, List<RowError> errors) {}

  String TECHNOLOGIES = "Technologies";
  String COMPETENCIES = "Competencies";
  String INDICATORS = "Indicators";
  String ROLE_TARGETS = "RoleTargets";
  int MAX_ROWS = 5000;
  /** Zip-bomb limits (R5 #4): at most 50x expansion per entry and 20 MB per inflated entry (POI: 100x, 4 GB). */
  double MIN_INFLATE_RATIO = 0.02;
  long MAX_ENTRY_BYTES = 20L * 1024 * 1024;

  Map<String, List<String>> HEADERS = Map.of(TECHNOLOGIES, List.of("code", "name"),
      COMPETENCIES, List.of("technology_code", "code", "name"),
      INDICATORS, List.of("competency_code", "code", "name", "description"),
      ROLE_TARGETS, List.of("role_code", "competency_code", "target_level"));
  Pattern TRIGGER = Pattern.compile("^[=+\\-@\\t\\r]");
  Pattern CODE = Pattern.compile(Taxonomy.CODE);
  Pattern LEVEL = Pattern.compile("10|[0-9]");

  // ---- export --------------------------------------------------------------------------------------------------

  static byte[] export(Model m) throws IOException {
    try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      sheet(wb, TECHNOLOGIES, m.technologies().stream().map(t -> new Object[] {t.code(), t.name()}).toList());
      sheet(wb, COMPETENCIES,
          m.competencies().stream().map(c -> new Object[] {c.technologyCode(), c.code(), c.name()}).toList());
      sheet(wb, INDICATORS, m.indicators().stream()
          .map(i -> new Object[] {i.competencyCode(), i.code(), i.name(), i.description()}).toList());
      sheet(wb, ROLE_TARGETS, m.roleTargets().stream()
          .map(r -> new Object[] {r.roleCode(), r.competencyCode(), r.targetLevel()}).toList());
      wb.write(out);
      return out.toByteArray();
    }
  }

  private static void sheet(Workbook wb, String name, List<Object[]> rows) {
    Sheet s = wb.createSheet(name);
    write(s.createRow(0), HEADERS.get(name).toArray());
    for (int i = 0; i < rows.size(); i++) {
      write(s.createRow(i + 1), rows.get(i));
    }
  }

  private static void write(Row row, Object[] values) {
    for (int c = 0; c < values.length; c++) {
      Cell cell = row.createCell(c);
      if (values[c] instanceof Integer n) {
        cell.setCellValue(n);
      } else if (values[c] != null) {
        String s = (String) values[c];
        cell.setCellValue(TRIGGER.matcher(s).find() ? "'" + s : s);
      }
    }
  }

  // ---- import --------------------------------------------------------------------------------------------------

  static Parsed parse(InputStream in) throws IOException {
    XSSFWorkbook wb;
    ZipSecureFile.setMinInflateRatio(MIN_INFLATE_RATIO);
    ZipSecureFile.setMaxEntrySize(MAX_ENTRY_BYTES);
    try {
      wb = new XSSFWorkbook(in);
    } catch (IOException | RuntimeException e) { // not an xlsx, corrupt, or refused by POI's zip-bomb limits
      return new Parsed(null, List.of(new RowError("", 0, "", Kind.UNREADABLE_FILE)));
    }
    List<RowError> errors = new ArrayList<>();
    List<Tech> technologies = new ArrayList<>();
    List<Comp> competencies = new ArrayList<>();
    List<Ind> indicators = new ArrayList<>();
    List<Target> targets = new ArrayList<>();
    Set<String> techCodes = new HashSet<>();
    Map<String, String> competencyTech = new HashMap<>();
    Set<String> indicatorKeys = new HashSet<>();
    Set<String> targetKeys = new HashSet<>();
    try (wb) {
      each(wb, TECHNOLOGIES, errors, c -> {
        String code = c.field(0, 64, true, CODE);
        String name = c.field(1, 200, true, null);
        if (code != null && !techCodes.add(code)) {
          c.fail(0, Kind.DUPLICATE);
        }
        technologies.add(new Tech(code, name));
      });
      each(wb, COMPETENCIES, errors, c -> {
        String tech = c.field(0, 64, true, CODE);
        String code = c.field(1, 64, true, CODE);
        String name = c.field(2, 200, true, null);
        if (tech != null && !techCodes.contains(tech)) {
          c.fail(0, Kind.UNKNOWN_PARENT);
        }
        if (code != null && competencyTech.containsKey(code)) {
          c.fail(1, Objects.equals(competencyTech.get(code), tech) ? Kind.DUPLICATE : Kind.CONFLICTING_PARENT);
        } else if (code != null) {
          competencyTech.put(code, tech);
        }
        competencies.add(new Comp(tech, code, name));
      });
      each(wb, INDICATORS, errors, c -> {
        String competency = c.field(0, 64, true, CODE);
        String code = c.field(1, 64, true, CODE);
        String name = c.field(2, 200, true, null);
        String description = c.field(3, 1000, false, null);
        if (competency != null && !competencyTech.containsKey(competency)) {
          c.fail(0, Kind.UNKNOWN_PARENT);
        }
        if (competency != null && code != null && !indicatorKeys.add(competency + "/" + code)) {
          c.fail(1, Kind.DUPLICATE);
        }
        indicators.add(new Ind(competency, code, name, description));
      });
      each(wb, ROLE_TARGETS, errors, c -> {
        String role = c.field(0, 64, true, CODE);
        String competency = c.field(1, 64, true, CODE);
        String text = c.field(2, 32, true, null);
        Integer level = null;
        if (text != null && !LEVEL.matcher(text).matches()) {
          c.fail(2, Kind.INVALID_LEVEL);
        } else if (text != null) {
          level = Integer.valueOf(text);
        }
        if (competency != null && !competencyTech.containsKey(competency)) {
          c.fail(1, Kind.UNKNOWN_PARENT);
        }
        if (role != null && competency != null && !targetKeys.add(role + "/" + competency)) {
          c.fail(0, Kind.DUPLICATE);
        }
        targets.add(new Target(role, competency, level));
      });
    }
    return new Parsed(new Model(technologies, competencies, indicators, targets), errors);
  }

  /** Header check, then the handler for every non-blank data row; structural problems stop that sheet only. */
  private static void each(Workbook wb, String name, List<RowError> errors, Consumer<Ctx> handler) {
    List<String> cols = HEADERS.get(name);
    Sheet s = wb.getSheet(name);
    if (s == null) {
      errors.add(new RowError(name, 0, "", Kind.MISSING_SHEET));
      return;
    }
    DataFormatter fmt = new DataFormatter();
    Row head = s.getRow(0);
    for (int c = 0; c < cols.size(); c++) {
      if (head == null || !cols.get(c).equals(fmt.formatCellValue(head.getCell(c)).strip())) {
        errors.add(new RowError(name, 1, cols.get(c), Kind.BAD_HEADER));
        return;
      }
    }
    if (s.getLastRowNum() > MAX_ROWS) {
      errors.add(new RowError(name, 0, "", Kind.TOO_MANY_ROWS));
      return;
    }
    Ctx ctx = new Ctx(errors, name, cols);
    for (int r = 1; r <= s.getLastRowNum(); r++) {
      Row row = s.getRow(r);
      if (row == null) {
        continue;
      }
      ctx.row = r + 1;
      ctx.values = new String[cols.size()];
      ctx.numeric = new boolean[cols.size()];
      boolean blank = true;
      for (int c = 0; c < cols.size(); c++) {
        Cell cell = row.getCell(c);
        boolean formula = cell != null && cell.getCellType() == CellType.FORMULA;
        ctx.values[c] = formula ? "=" + cell.getCellFormula() : fmt.formatCellValue(cell);
        ctx.numeric[c] = cell != null && cell.getCellType() == CellType.NUMERIC;
        blank &= ctx.values[c].isBlank();
      }
      if (!blank) {
        handler.accept(ctx);
      }
    }
  }

  /** The row being validated; every check records its error here. */
  final class Ctx {
    private final List<RowError> errors;
    private final String sheet;
    private final List<String> cols;
    private int row;
    private String[] values;
    private boolean[] numeric; // a number cannot be a formula, so a negative level is a level error, not an injection

    Ctx(List<RowError> errors, String sheet, List<String> cols) {
      this.errors = errors;
      this.sheet = sheet;
      this.cols = cols;
    }

    /** The stripped cell text, or null (after recording the error) when it is not acceptable. */
    String field(int i, int max, boolean required, Pattern pattern) {
      String raw = values[i];
      if (!numeric[i] && TRIGGER.matcher(raw).find()) {
        return fail(i, Kind.FORMULA_INJECTION);
      }
      String s = raw.strip();
      if (s.isEmpty()) {
        return required ? fail(i, Kind.MISSING_FIELD) : null;
      }
      if (s.length() > max) {
        return fail(i, Kind.TOO_LONG);
      }
      return pattern != null && !pattern.matcher(s).matches() ? fail(i, Kind.INVALID_CODE) : s;
    }

    String fail(int i, Kind kind) {
      errors.add(new RowError(sheet, row, cols.get(i), kind));
      return null;
    }
  }
}
