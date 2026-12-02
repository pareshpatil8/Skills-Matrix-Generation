package com.smg.report;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** Renders export lines (metadata lines have one cell, table lines one cell per field) as XLSX or PDF. */
interface ReportFiles {
  /** Cells Excel would read as a formula once re-saved as text get a leading quote (as TaxonomyExcel does). */
  Pattern FORMULA = Pattern.compile("^[=+\\-@\\t\\r]");
  int PAGE_LINES = 55;
  /** Courier 7 pt is 4.2 pt per character: 180 characters fit the landscape A4 text width. */
  Pattern WRAP = Pattern.compile(".{1,180}");
  /** shortcut: the standard Courier font only encodes WinAnsi, so non-ASCII prints as '?'; embed a TTF if needed. */
  Pattern NON_ASCII = Pattern.compile("[^\\x20-\\x7E]");

  static byte[] xlsx(List<String[]> lines) throws IOException {
    try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      XSSFSheet sheet = wb.createSheet("Export");
      for (int r = 0; r < lines.size(); r++) {
        Row row = sheet.createRow(r);
        String[] cells = lines.get(r);
        for (int c = 0; c < cells.length; c++) {
          row.createCell(c).setCellValue(FORMULA.matcher(cells[c]).find() ? "'" + cells[c] : cells[c]);
        }
      }
      wb.write(out);
      return out.toByteArray();
    }
  }

  static byte[] pdf(List<String[]> lines) throws IOException {
    List<String> text = lines.stream().map(l -> NON_ASCII.matcher(String.join(" | ", l)).replaceAll("?"))
        .flatMap(l -> WRAP.matcher(l).results().map(MatchResult::group)).toList();
    try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      PDType1Font font = new PDType1Font(Standard14Fonts.FontName.COURIER);
      for (int from = 0; from < text.size(); from += PAGE_LINES) {
        PDPage page = new PDPage(new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth()));
        doc.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
          cs.beginText();
          cs.setFont(font, 7);
          cs.setLeading(9);
          cs.newLineAtOffset(36, 559);
          for (String line : text.subList(from, Math.min(from + PAGE_LINES, text.size()))) {
            cs.showText(line);
            cs.newLine();
          }
          cs.endText();
        }
      }
      doc.save(out);
      return out.toByteArray();
    }
  }
}
