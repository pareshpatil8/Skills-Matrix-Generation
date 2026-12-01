package com.smg.evidence;

import java.util.regex.Pattern;

/**
 * Removes what is not executable from added source before a typed validator matches it (CR-03): comments always
 * (Java, TS/JS, properties, yaml) and, on request, string literals. A comment or a string must never earn a claim.
 */
final class Code {
  private static final Pattern CONFIG_COMMENT = Pattern.compile("(?m)(?:^[ \\t]*[#!]|[ \\t]#).*$");

  private Code() {
  }

  /** The text without comments; string literals stay. */
  static String uncommented(String path, String text) {
    return path.endsWith(".properties") || path.endsWith(".yml") || path.endsWith(".yaml")
        ? CONFIG_COMMENT.matcher(text).replaceAll("") : scan(text, false);
  }

  /** The text without comments and with every string literal emptied. */
  static String withoutStrings(String text) {
    return scan(text, true);
  }

  private static String scan(String text, boolean dropStrings) {
    StringBuilder out = new StringBuilder();
    int i = 0;
    while (i < text.length()) {
      char c = text.charAt(i);
      if (text.startsWith("//", i)) {
        int eol = text.indexOf('\n', i);
        i = eol == -1 ? text.length() : eol; // the newline stays
      } else if (text.startsWith("/*", i)) {
        int end = text.indexOf("*/", i + 2);
        i = end == -1 ? text.length() : end + 2;
        out.append(' ');
      } else if (c == '"' || c == '\'' || c == '`') {
        int end = stringEnd(text, i);
        out.append(dropStrings ? "" + c + c : text.substring(i, end));
        i = end;
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  /** Index after the literal opened at {@code open}; a quote or apostrophe literal ends at the line end if unclosed. */
  private static int stringEnd(String text, int open) {
    char quote = text.charAt(open);
    int j = open + 1;
    while (j < text.length()) {
      char c = text.charAt(j);
      if (c == '\\') {
        j += 2;
      } else if (c == quote) {
        return j + 1;
      } else if (c == '\n' && quote != '`') {
        return j;
      } else {
        j++;
      }
    }
    return text.length();
  }
}
