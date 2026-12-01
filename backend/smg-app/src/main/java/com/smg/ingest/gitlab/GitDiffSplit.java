package com.smg.ingest.gitlab;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Splits the stored {@code git_diff} (one {@code git diff base head} for the whole merge request, T37) per file. The
 * result maps each file's new path to its diff from the first hunk (or the "Binary files" line) on, the same shape as
 * GitLab's per-file {@code diff}, so callers can use it in place of a truncated API diff.
 */
public final class GitDiffSplit {
  private static final String FILE = "diff --git ";

  private GitDiffSplit() {
  }

  /** New path to diff body of a payload: empty when the version has no git diff. */
  public static Map<String, String> of(JsonNode payload) {
    JsonNode git = payload.path("git_diff");
    return git.isString() ? byNewPath(git.asString()) : Map.of();
  }

  static Map<String, String> byNewPath(String gitDiff) {
    Map<String, String> files = new LinkedHashMap<>();
    String[] lines = gitDiff.split("\n", -1);
    int i = 0;
    while (i < lines.length) {
      if (!lines[i].startsWith(FILE)) {
        i++;
        continue;
      }
      String path = lines[i].substring(lines[i].lastIndexOf(" b/") + 3); // right unless a path holds " b/"
      int end = i + 1;
      while (end < lines.length && !lines[end].startsWith(FILE)) {
        end++;
      }
      int body = end;
      for (int j = i + 1; j < end && body == end; j++) {
        String line = lines[j];
        if (line.startsWith("rename to ")) {
          path = line.substring("rename to ".length());
        } else if (line.startsWith("+++ b/")) {
          path = line.substring("+++ b/".length());
        } else if (line.startsWith("@@") || line.startsWith("Binary files ")) {
          body = j;
        }
      }
      files.put(path, String.join("\n", Arrays.copyOfRange(lines, body, end)));
      i = end;
    }
    return files;
  }
}
