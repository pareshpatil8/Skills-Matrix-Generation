package com.smg.report;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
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
  /** DejaVu Sans Mono (license beside it) is monospaced (0.602 em), so the 180-column wrap holds; it has no CJK or emoji. */
  String FONT = "/fonts/DejaVuSansMono.ttf";
  /** A code point the font lacks (control, CJK, emoji, unpaired surrogate) prints as this. */
  String REPLACEMENT = "?";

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
    try (TrueTypeFont ttf = new TTFParser().parse(new RandomAccessReadBuffer(ReportFiles.class.getResourceAsStream(FONT)));
        PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      CmapLookup cmap = ttf.getUnicodeCmapLookup();
      List<String> text = lines.stream().map(l -> printable(String.join(" | ", l), cmap))
          .flatMap(l -> WRAP.matcher(l).results().map(MatchResult::group)).toList();
      PDType0Font font = PDType0Font.load(doc, ttf, true);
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

  /** Control characters (tab, CR, LF, ...) have no glyph in the font either, so they are replaced too. */
  static String printable(String line, CmapLookup cmap) {
    StringBuilder sb = new StringBuilder();
    line.codePoints().forEach(cp -> sb.append(cmap.getGlyphId(cp) == 0 ? REPLACEMENT : Character.toString(cp)));
    return sb.toString();
  }
}
