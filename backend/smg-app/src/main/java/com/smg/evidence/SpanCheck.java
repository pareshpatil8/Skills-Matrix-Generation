package com.smg.evidence;

import java.util.stream.IntStream;

/** Step 3: the cited version is this part's, the path is one of its files and every cited line lies in its diff. */
final class SpanCheck implements Check {
  @Override
  public String check(Finding f, Part p) {
    Part.FileFacts file = p.files().get(f.path());
    if (f.objectVersionId() != p.versionId() || file == null) {
      return "SOURCE_NOT_FOUND";
    }
    return IntStream.rangeClosed(f.lineFrom(), f.lineTo()).allMatch(file.lines()::containsKey) ? null
        : "SPAN_OUT_OF_RANGE";
  }
}
