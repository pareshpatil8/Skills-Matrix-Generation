package com.smg.evidence;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.ArrayList;
import java.util.List;

/**
 * Qwen context budget (T52). {@link #tokens} is a conservative estimate without a tokenizer dependency: UTF-8 bytes
 * divided by 3, rounded up. That holds for code and CJK text; extreme punctuation-only input can still exceed it, which
 * is why the safety margin exists and why a context-length answer from the server splits a request once more.
 * {@link #split} packs a part's numbered new-side lines into requests of at most the given bytes, always on line
 * boundaries (a file continues in the next request under its own "file" line), so cited line numbers stay valid.
 */
interface Budget {
  int BYTES_PER_TOKEN = 3;

  /** One numbered new-side line of one file. */
  record Unit(String path, int line, String text) {}

  /** The requests' lines and what could not be sent in full (reported as coverage limitations). */
  record Plan(List<List<Unit>> slices, List<String> limitations) {}

  static int bytes(String text) {
    return text.getBytes(UTF_8).length;
  }

  static int tokens(String text) {
    return (bytes(text) + BYTES_PER_TOKEN - 1) / BYTES_PER_TOKEN;
  }

  static List<Unit> units(Part part) {
    List<Unit> units = new ArrayList<>();
    part.files().forEach((path, file) -> file.lines().forEach((n, text) -> units.add(new Unit(path, n, text))));
    return units;
  }

  /** The prompt text of the lines, in the format the model is shown: a "file" line, then "number text" lines. */
  static String render(List<Unit> units) {
    StringBuilder out = new StringBuilder();
    String open = null;
    for (Unit u : units) {
      if (!u.path().equals(open)) {
        open = u.path();
        out.append(fileLine(open));
      }
      out.append(lineText(u));
    }
    return out.toString();
  }

  /**
   * Greedy, deterministic packing. A line that cannot fit even alone is cut at a character boundary and reported; with
   * no room at all nothing is sent and that is reported. Without lines one empty request remains.
   */
  static Plan split(List<Unit> units, int maxBytes) {
    if (maxBytes < 1) {
      return new Plan(List.of(), List.of("NO_ROOM_FOR_LINES"));
    }
    List<List<Unit>> slices = new ArrayList<>();
    List<String> limitations = new ArrayList<>();
    List<Unit> current = new ArrayList<>();
    String open = null;
    int used = 0;
    for (Unit u : units) {
      boolean newFile = !u.path().equals(open);
      int cost = bytes(lineText(u)) + (newFile ? bytes(fileLine(u.path())) : 0);
      if (used > 0 && used + cost > maxBytes) {
        slices.add(current);
        current = new ArrayList<>();
        used = 0;
        cost = bytes(lineText(u)) + bytes(fileLine(u.path()));
      }
      Unit sent = u;
      if (cost > maxBytes) { // only possible alone in a request
        int room = maxBytes - bytes(fileLine(u.path())) - bytes(u.line() + " ") - 1;
        sent = new Unit(u.path(), u.line(), cut(u.text(), room));
        limitations.add("TRUNCATED_LINE " + u.path() + ":" + u.line());
        cost = maxBytes;
      }
      current.add(sent);
      used += cost;
      open = u.path();
    }
    slices.add(current);
    return new Plan(slices, limitations);
  }

  /** Two halves split on a line boundary; empty when the request has fewer than two lines. */
  static List<List<Unit>> halves(List<Unit> slice) {
    int mid = slice.size() / 2;
    return mid == 0 ? List.of() : List.of(slice.subList(0, mid), slice.subList(mid, slice.size()));
  }

  /** The longest prefix of at most {@code maxBytes} UTF-8 bytes that does not split a character. */
  static String cut(String text, int maxBytes) {
    byte[] b = text.getBytes(UTF_8);
    int n = Math.max(0, Math.min(maxBytes, b.length));
    while (n < b.length && (b[n] & 0xC0) == 0x80) {
      n--;
    }
    return new String(b, 0, n, UTF_8);
  }

  private static String fileLine(String path) {
    return "file " + path + "\n";
  }

  private static String lineText(Unit u) {
    return u.line() + " " + u.text() + "\n";
  }
}
