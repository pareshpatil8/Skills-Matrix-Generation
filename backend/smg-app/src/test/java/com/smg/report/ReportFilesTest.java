package com.smg.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class ReportFilesTest {
  static List<List<String>> cells(byte[] xlsx) throws IOException {
    try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
      List<List<String>> out = new ArrayList<>();
      for (Row r : wb.getSheet("Export")) {
        List<String> row = new ArrayList<>();
        r.forEach(c -> row.add(c.getStringCellValue()));
        out.add(row);
      }
      return out;
    }
  }

  /** Text of each page, plus where the first glyph of the document sits. */
  record Pdf(List<String> pages, float x, float y) {
  }

  static Pdf text(byte[] pdf) throws IOException {
    try (PDDocument doc = Loader.loadPDF(pdf)) {
      float[] first = new float[] {-1, -1};
      PDFTextStripper s = new PDFTextStripper() {
        @Override
        protected void writeString(String text, List<TextPosition> positions) throws IOException {
          if (first[0] < 0) {
            first[0] = positions.get(0).getXDirAdj();
            first[1] = positions.get(0).getYDirAdj();
          }
          super.writeString(text, positions);
        }
      };
      s.setLineSeparator("\n");
      List<String> pages = new ArrayList<>();
      for (int p = 1; p <= doc.getNumberOfPages(); p++) {
        s.setStartPage(p);
        s.setEndPage(p);
        pages.add(s.getText(doc));
      }
      return new Pdf(pages, first[0], first[1]);
    }
  }

  @Test
  void xlsxWritesEachLineAsARowAndQuotesFormulaTriggers() throws IOException {
    byte[] file = ReportFiles.xlsx(List.of(new String[] {"Title"}, new String[] {"=SUM(A1)", "+1", "-1", "@x"},
        new String[] {"\tt", "\rr", "a=b", ""}));
    assertThat(cells(file)).containsExactly(List.of("Title"), List.of("'=SUM(A1)", "'+1", "'-1", "'@x"),
        List.of("'\tt", "'\rr", "a=b", ""));
  }

  @Test
  void pdfPrintsLinesTopLeftJoinedAndWrapped() throws IOException {
    String longLine = "x".repeat(181);
    byte[] file = ReportFiles.pdf(List.of(new String[] {"Title"}, new String[] {"a", "b"},
        new String[] {"z\u001f~"}, new String[] {longLine}));
    Pdf pdf = text(file);
    try (PDDocument doc = Loader.loadPDF(file)) { // the text object is closed (BT ... ET)
      List<Object> ops = new PDFStreamParser(doc.getPage(0)).parse();
      assertThat(ops.getLast()).isEqualTo(Operator.getOperator("ET"));
    }
    assertThat(pdf.pages()).containsExactly("Title\na | b\nz?~\n" + "x".repeat(180) + "\nx\n");
    assertThat(pdf.x()).isEqualTo(36f);
    assertThat(pdf.y()).isEqualTo(595.27563f - 559f, org.assertj.core.data.Offset.offset(0.5f));
  }

  @Test
  void pdfStartsANewPageEvery55Lines() throws IOException {
    List<String[]> lines = IntStream.range(0, 111).mapToObj(i -> new String[] {"l" + i}).toList();
    assertThat(text(ReportFiles.pdf(lines.subList(0, 55))).pages()).hasSize(1);
    List<String> pages = text(ReportFiles.pdf(lines)).pages();
    assertThat(pages).hasSize(3);
    assertThat(pages.get(1)).startsWith("l55\n").endsWith("l109\n");
    assertThat(pages.get(2)).isEqualTo("l110\n");
  }

  @Test
  void pdfEmbedsUnicodeAndReplacesWhatTheFontLacks() throws IOException {
    String supported = "José Zoë Łódź Ωμέγα Привет";
    byte[] file = ReportFiles.pdf(List.<String[]>of(new String[] {supported, "漢字", "😀", "a\tb\u001fc", "\ud800x"}));
    assertThat(text(file).pages()).containsExactly(supported + " | ?? | ? | a?b?c | ?x\n");
    try (PDDocument doc = Loader.loadPDF(file)) {
      assertThat(doc.getPage(0).getResources().getFontNames()).hasSize(1);
      assertThat(doc.getPage(0).getResources().getFont(doc.getPage(0).getResources().getFontNames().iterator().next())
          .getName()).matches("[A-Z]{6}\\+DejaVuSansMono");
    }
  }
}
