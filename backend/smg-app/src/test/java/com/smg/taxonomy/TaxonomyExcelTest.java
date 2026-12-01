package com.smg.taxonomy;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.taxonomy.Taxonomy.Comp;
import com.smg.taxonomy.Taxonomy.Ind;
import com.smg.taxonomy.Taxonomy.Model;
import com.smg.taxonomy.Taxonomy.Target;
import com.smg.taxonomy.Taxonomy.Tech;
import com.smg.taxonomy.TaxonomyExcel.Kind;
import com.smg.taxonomy.TaxonomyExcel.Parsed;
import com.smg.taxonomy.TaxonomyExcel.RowError;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** PR-F005 / threat row 25: workbook parsing, row-level errors, formula-injection handling. No Spring, no database. */
class TaxonomyExcelTest {
  record Formula(String text) {}

  static final List<String> H_T = List.of("code", "name");
  static final List<String> H_C = List.of("technology_code", "code", "name");
  static final List<String> H_I = List.of("competency_code", "code", "name", "description");
  static final List<String> H_R = List.of("role_code", "competency_code", "target_level");

  /** A valid baseline workbook; tests replace a sheet's rows to inject one defect. */
  static List<List<Object>> rows(Object[]... rows) {
    return Arrays.stream(rows).map(r -> Arrays.asList(r)).toList();
  }

  static final List<List<Object>> TECH = rows(new Object[] {"JAVA", "Java"});
  static final List<List<Object>> COMP = rows(new Object[] {"JAVA", "SPRING", "Spring"});
  static final List<List<Object>> IND = rows(new Object[] {"SPRING", "DI", "Dependency injection", "Observable"});
  static final List<List<Object>> TARGET = rows(new Object[] {"SENIOR", "SPRING", 7});

  static byte[] book(List<List<Object>> tech, List<List<Object>> comp, List<List<Object>> ind, List<List<Object>> target)
      throws IOException {
    try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      fill(wb, "Technologies", H_T, tech);
      fill(wb, "Competencies", H_C, comp);
      fill(wb, "Indicators", H_I, ind);
      fill(wb, "RoleTargets", H_R, target);
      wb.write(out);
      return out.toByteArray();
    }
  }

  static void fill(XSSFWorkbook wb, String name, List<String> header, List<List<Object>> data) {
    Sheet s = wb.createSheet(name);
    put(s.createRow(0), new ArrayList<Object>(header));
    for (int i = 0; i < data.size(); i++) {
      put(s.createRow(i + 1), data.get(i));
    }
  }

  static void put(Row row, List<Object> values) {
    for (int c = 0; c < values.size(); c++) {
      Object v = values.get(c);
      Cell cell = row.createCell(c);
      if (v instanceof Number n) {
        cell.setCellValue(n.doubleValue());
      } else if (v instanceof Formula f) {
        cell.setCellFormula(f.text());
      } else if (v != null) {
        cell.setCellValue((String) v);
      }
    }
  }

  static Parsed parse(byte[] bytes) throws IOException {
    return TaxonomyExcel.parse(new ByteArrayInputStream(bytes));
  }

  static List<RowError> errors(List<List<Object>> tech, List<List<Object>> comp, List<List<Object>> ind,
      List<List<Object>> target) throws IOException {
    return parse(book(tech, comp, ind, target)).errors();
  }

  static RowError err(String sheet, int row, String column, Kind kind) {
    return new RowError(sheet, row, column, kind);
  }

  // ---- happy path ----------------------------------------------------------------------------------------------

  @Test
  void validWorkbookParsesAndExportRoundTrips() throws IOException {
    Parsed p = parse(book(TECH, COMP, IND, TARGET));
    assertThat(p.errors()).isEmpty();
    Model expected = new Model(List.of(new Tech("JAVA", "Java")), List.of(new Comp("JAVA", "SPRING", "Spring")),
        List.of(new Ind("SPRING", "DI", "Dependency injection", "Observable")),
        List.of(new Target("SENIOR", "SPRING", 7)));
    assertThat(p.model()).isEqualTo(expected);
    assertThat(parse(TaxonomyExcel.export(p.model())).model()).isEqualTo(expected);
  }

  @Test
  void optionalDescriptionBlankLevelAsTextAndBoundariesAreAccepted() throws IOException {
    Parsed p = parse(book(TECH, COMP, rows(new Object[] {"SPRING", "DI", "Name", null}),
        rows(new Object[] {"A", "SPRING", "0"}, new Object[] {"B", "SPRING", " 10 "}, new Object[] {"C", "SPRING", 5})));
    assertThat(p.errors()).isEmpty();
    assertThat(p.model().indicators().get(0).description()).isNull();
    assertThat(p.model().roleTargets()).extracting(Target::targetLevel).containsExactly(0, 10, 5);
  }

  @Test
  void blankAndMissingRowsAreSkippedAndRowNumbersAreExcelRows() throws IOException {
    byte[] bytes;
    try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(book(TECH, COMP, IND, TARGET)));
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      Sheet s = wb.getSheet("Technologies");
      s.createRow(3).createCell(0).setCellValue("  "); // row 2 is missing (null), row 3 is blank
      put(s.createRow(5), Arrays.asList("lower", "Bad")); // Excel row 6
      wb.write(out);
      bytes = out.toByteArray();
    }
    assertThat(parse(bytes).errors()).containsExactly(err("Technologies", 6, "code", Kind.INVALID_CODE));
  }

  // ---- export escaping -----------------------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {"=1+1", "+1", "-1", "@SUM(A1)", "\t=1", "\r=1"})
  void exportEscapesCellsThatStartLikeAFormula(String value) throws IOException {
    byte[] bytes = TaxonomyExcel.export(new Model(List.of(new Tech("JAVA", value)), List.of(),
        List.of(new Ind("X", "Y", "n", value)), List.of()));
    try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      assertThat(wb.getSheet("Technologies").getRow(1).getCell(1).getStringCellValue()).isEqualTo("'" + value);
      assertThat(wb.getSheet("Indicators").getRow(1).getCell(3).getStringCellValue()).isEqualTo("'" + value);
      assertThat(wb.getSheet("Technologies").getRow(1).getCell(0).getStringCellValue()).isEqualTo("JAVA");
    }
  }

  @Test
  void exportLeavesOrdinaryTextAndNumbersAlone() throws IOException {
    byte[] bytes = TaxonomyExcel.export(new Model(List.of(new Tech("JAVA", "a=b+c-d@e '=x")), List.of(), List.of(),
        List.of(new Target("R", "C", 3))));
    try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      assertThat(wb.getSheet("Technologies").getRow(1).getCell(1).getStringCellValue()).isEqualTo("a=b+c-d@e '=x");
      assertThat(wb.getSheet("RoleTargets").getRow(1).getCell(2).getNumericCellValue()).isEqualTo(3.0);
      assertThat(wb.getSheet("Technologies").getRow(0).getCell(0).getStringCellValue()).isEqualTo("code");
    }
  }

  // ---- import: formula injection -------------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(strings = {"=cmd|' /C calc'!A0", "+1", "-1", "@SUM(1)", "\t1", "\r1"})
  void importRejectsFormulaLookingText(String value) throws IOException {
    assertThat(errors(rows(new Object[] {"JAVA", value}), COMP, rows(new Object[] {"SPRING", "DI", "N", value}), TARGET))
        .containsExactly(err("Technologies", 2, "name", Kind.FORMULA_INJECTION),
            err("Indicators", 2, "description", Kind.FORMULA_INJECTION));
  }

  @Test
  void importRejectsRealFormulaCells() throws IOException {
    assertThat(errors(rows(new Object[] {"JAVA", new Formula("1+1")}), COMP, IND, TARGET))
        .containsExactly(err("Technologies", 2, "name", Kind.FORMULA_INJECTION));
  }

  @Test
  void leadingApostropheAndInnerSymbolsAreOrdinaryText() throws IOException {
    Parsed p = parse(book(rows(new Object[] {"JAVA", "'=x a+b"}), COMP, IND, TARGET));
    assertThat(p.errors()).isEmpty();
    assertThat(p.model().technologies().get(0).name()).isEqualTo("'=x a+b");
  }

  // ---- import: every row-error kind ----------------------------------------------------------------------------

  @Test
  void unreadableFiles() throws IOException {
    for (byte[] bytes : new byte[][] {"not a workbook".getBytes(), new byte[0]}) {
      assertThat(parse(bytes).errors()).containsExactly(err("", 0, "", Kind.UNREADABLE_FILE));
    }
  }

  @Test
  void missingSheets() throws IOException {
    byte[] bytes;
    try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      wb.createSheet("Other");
      wb.write(out);
      bytes = out.toByteArray();
    }
    assertThat(parse(bytes).errors()).containsExactly(err("Technologies", 0, "", Kind.MISSING_SHEET),
        err("Competencies", 0, "", Kind.MISSING_SHEET), err("Indicators", 0, "", Kind.MISSING_SHEET),
        err("RoleTargets", 0, "", Kind.MISSING_SHEET));
  }

  @Test
  void badOrMissingHeaderStopsOnlyThatSheet() throws IOException {
    byte[] bytes;
    try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(book(TECH, COMP, IND, TARGET)));
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      wb.getSheet("Technologies").getRow(0).getCell(1).setCellValue("title");
      wb.getSheet("Competencies").removeRow(wb.getSheet("Competencies").getRow(0));
      wb.write(out);
      bytes = out.toByteArray();
    }
    assertThat(parse(bytes).errors()).containsExactly(err("Technologies", 1, "name", Kind.BAD_HEADER),
        err("Competencies", 1, "technology_code", Kind.BAD_HEADER),
        err("Indicators", 2, "competency_code", Kind.UNKNOWN_PARENT),
        err("RoleTargets", 2, "competency_code", Kind.UNKNOWN_PARENT));
  }

  @Test
  void tooManyRows() throws IOException {
    byte[] bytes;
    try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(book(TECH, COMP, IND, TARGET)));
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      wb.getSheet("Technologies").createRow(TaxonomyExcel.MAX_ROWS + 1);
      wb.getSheet("Indicators").createRow(TaxonomyExcel.MAX_ROWS); // exactly at the limit is fine
      wb.write(out);
      bytes = out.toByteArray();
    }
    assertThat(parse(bytes).errors()).containsExactly(err("Technologies", 0, "", Kind.TOO_MANY_ROWS),
        err("Competencies", 2, "technology_code", Kind.UNKNOWN_PARENT)); // the other sheets still validate
  }

  @Test
  void missingFieldsInvalidCodesAndTooLongValues() throws IOException {
    String l65 = "A".repeat(65);
    assertThat(errors(
        rows(new Object[] {"", "n"}, new Object[] {"low", "n"}, new Object[] {l65, "n"}, new Object[] {"OK", "x".repeat(201)},
            new Object[] {"OK2", " "}, new Object[] {"A".repeat(64), "n"}, new Object[] {"B", "x".repeat(200)}),
        List.of(), rows(new Object[] {"X", "Y", "n", "d".repeat(1001)}), List.of()))
        .containsExactly(err("Technologies", 2, "code", Kind.MISSING_FIELD), err("Technologies", 3, "code", Kind.INVALID_CODE),
            err("Technologies", 4, "code", Kind.TOO_LONG), err("Technologies", 5, "name", Kind.TOO_LONG),
            err("Technologies", 6, "name", Kind.MISSING_FIELD),
            err("Indicators", 2, "description", Kind.TOO_LONG),
            err("Indicators", 2, "competency_code", Kind.UNKNOWN_PARENT));
  }

  @Test
  void duplicates() throws IOException {
    assertThat(errors(rows(new Object[] {"JAVA", "a"}, new Object[] {"JAVA", "b"}),
        rows(new Object[] {"JAVA", "SPRING", "s"}, new Object[] {"JAVA", "SPRING", "again"}),
        rows(new Object[] {"SPRING", "DI", "n", null}, new Object[] {"SPRING", "DI", "n2", null}),
        rows(new Object[] {"R", "SPRING", 1}, new Object[] {"R", "SPRING", 2})))
        .containsExactly(err("Technologies", 3, "code", Kind.DUPLICATE), err("Competencies", 3, "code", Kind.DUPLICATE),
            err("Indicators", 3, "code", Kind.DUPLICATE), err("RoleTargets", 3, "role_code", Kind.DUPLICATE));
  }

  @Test
  void sameCodeInTwoPlacesIsAllowedOnlyWhereTheModelAllowsIt() throws IOException {
    // the same indicator code under two competencies and the same competency in two roles are fine
    assertThat(errors(rows(new Object[] {"JAVA", "a"}),
        rows(new Object[] {"JAVA", "C1", "c"}, new Object[] {"JAVA", "C2", "c"}),
        rows(new Object[] {"C1", "DI", "n", null}, new Object[] {"C2", "DI", "n", null}),
        rows(new Object[] {"R1", "C1", 1}, new Object[] {"R2", "C1", 1}))).isEmpty();
  }

  @Test
  void conflictingParents() throws IOException {
    assertThat(errors(rows(new Object[] {"JAVA", "a"}, new Object[] {"NG", "b"}),
        rows(new Object[] {"JAVA", "SPRING", "s"}, new Object[] {"NG", "SPRING", "s"}), IND, TARGET))
        .containsExactly(err("Competencies", 3, "code", Kind.CONFLICTING_PARENT));
  }

  @Test
  void unknownParents() throws IOException {
    assertThat(errors(TECH, rows(new Object[] {"NOPE", "SPRING", "s"}),
        rows(new Object[] {"GHOST", "DI", "n", null}), rows(new Object[] {"R", "GHOST", 1})))
        .containsExactly(err("Competencies", 2, "technology_code", Kind.UNKNOWN_PARENT),
            err("Indicators", 2, "competency_code", Kind.UNKNOWN_PARENT),
            err("RoleTargets", 2, "competency_code", Kind.UNKNOWN_PARENT));
  }

  @Test
  void invalidAndMissingLevels() throws IOException {
    assertThat(errors(TECH, COMP, IND, rows(new Object[] {"A", "SPRING", 11}, new Object[] {"B", "SPRING", -1},
        new Object[] {"C", "SPRING", 5.5}, new Object[] {"D", "SPRING", "abc"}, new Object[] {"E", "SPRING", "-1"},
        new Object[] {"F", "SPRING", null}, new Object[] {"G", "SPRING", "1".repeat(33)}, new Object[] {"H", "SPRING", "05"})))
        .containsExactly(err("RoleTargets", 2, "target_level", Kind.INVALID_LEVEL),
            err("RoleTargets", 3, "target_level", Kind.INVALID_LEVEL),
            err("RoleTargets", 4, "target_level", Kind.INVALID_LEVEL),
            err("RoleTargets", 5, "target_level", Kind.INVALID_LEVEL),
            err("RoleTargets", 6, "target_level", Kind.FORMULA_INJECTION),
            err("RoleTargets", 7, "target_level", Kind.MISSING_FIELD),
            err("RoleTargets", 8, "target_level", Kind.TOO_LONG),
            err("RoleTargets", 9, "target_level", Kind.INVALID_LEVEL));
  }

  @Test
  void everyProblemInEverySheetIsReportedTogether() throws IOException {
    assertThat(errors(rows(new Object[] {"low", "n"}), rows(new Object[] {"NOPE", "bad", ""}),
        rows(new Object[] {"X", "", "n", null}), rows(new Object[] {"", "", 99})))
        .extracting(RowError::sheet).containsExactly("Technologies", "Competencies", "Competencies", "Competencies",
            "Indicators", "Indicators", "RoleTargets", "RoleTargets", "RoleTargets");
  }

  @Test
  void missingParentCodesReportOnlyTheMissingField() throws IOException {
    assertThat(errors(TECH, rows(new Object[] {null, "SPRING", "s"}),
        rows(new Object[] {null, "DI", "n", null}, new Object[] {"SPRING", null, "n", null}),
        rows(new Object[] {null, "SPRING", 1}, new Object[] {"R", null, 1}, new Object[] {"R", "SPRING", 1})))
        .containsExactly(err("Competencies", 2, "technology_code", Kind.MISSING_FIELD),
            err("Indicators", 2, "competency_code", Kind.MISSING_FIELD),
            err("Indicators", 3, "code", Kind.MISSING_FIELD),
            err("RoleTargets", 2, "role_code", Kind.MISSING_FIELD),
            err("RoleTargets", 3, "competency_code", Kind.MISSING_FIELD));
  }

  /** A valid workbook plus one extra zip entry: {@code random} incompressible bytes, then {@code zeros} zero bytes. */
  static byte[] padded(int random, int zeros) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(
            new java.io.ByteArrayInputStream(book(TECH, COMP, IND, TARGET)));
        java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
      for (java.util.zip.ZipEntry e; (e = in.getNextEntry()) != null; ) {
        zip.putNextEntry(new java.util.zip.ZipEntry(e.getName()));
        in.transferTo(zip);
      }
      zip.putNextEntry(new java.util.zip.ZipEntry("xl/pad.xml"));
      byte[] noise = new byte[random];
      new java.util.Random(1).nextBytes(noise);
      zip.write(noise);
      zip.write(new byte[zeros]);
      zip.closeEntry();
    }
    return out.toByteArray();
  }

  /**
   * R5 #4: POI's defaults (100x, 4 GB) would accept both files; ours (50x, 20 MB) refuse a ~70x entry and a 21 MB one.
   * Defaults are restored first because the limits are JVM-global.
   */
  @ParameterizedTest
  @CsvSource({"30000, 2000000", "22020096, 0"})
  void zipBombsAreRefusedByTheExplicitLimits(int random, int zeros) throws IOException {
    byte[] bomb = padded(random, zeros);
    org.apache.poi.openxml4j.util.ZipSecureFile.setMinInflateRatio(0.01);
    org.apache.poi.openxml4j.util.ZipSecureFile.setMaxEntrySize(0xFFFFFFFFL);
    try (XSSFWorkbook accepted = new XSSFWorkbook(new java.io.ByteArrayInputStream(bomb))) {
      assertThat(accepted.getNumberOfSheets()).isEqualTo(4);
    }
    assertThat(parse(bomb).errors()).containsExactly(err("", 0, "", Kind.UNREADABLE_FILE));
    assertThat(parse(padded(30000, 1000000)).errors()).isEmpty(); // ~35x is a normal workbook
  }
}
