package com.smg.ingest.gitlab;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The supported GitLab majors: the latest and the three before it (T50). Pure functions, shared by the connection test and the collector. */
public interface GitLabVersion {
  int DEFAULT_MIN_MAJOR = 16;
  int DEFAULT_MAX_TESTED_MAJOR = 19;

  enum Support { OK, TOO_OLD, ABOVE_TESTED, UNPARSEABLE }

  Pattern MAJOR = Pattern.compile("^(\\d{1,4})\\.\\d{1,4}");

  /** Support of a {@code /version} string such as {@code 18.1.1-ee}; the range is inclusive. */
  static Support support(String version, int minMajor, int maxTestedMajor) {
    Matcher m = MAJOR.matcher(version);
    if (!m.find()) {
      return Support.UNPARSEABLE;
    }
    int major = Integer.parseInt(m.group(1));
    return major < minMajor ? Support.TOO_OLD : major > maxTestedMajor ? Support.ABOVE_TESTED : Support.OK;
  }

  /** Rejects an inverted range at startup. */
  static void check(int minMajor, int maxTestedMajor) {
    if (minMajor > maxTestedMajor) {
      throw new IllegalArgumentException("smg.gitlab.min-major must not exceed smg.gitlab.max-tested-major");
    }
  }
}
