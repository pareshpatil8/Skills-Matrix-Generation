package com.smg.extract;

import com.smg.ingest.gitlab.GitDiffSplit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Attribution-preserving change set of one merge request version (PRD §18.2): parent MR, its commits, per-file hunks,
 * review notes and the contributors linked by attribution (T10). Where the version carries the complete {@code git_diff}
 * (T37), each file's hunks come from it instead of the API diff GitLab truncated.
 */
record ChangeSet(long mergeRequestIid, List<String> commits, List<FileChange> files, List<Review> reviews,
    List<String> contributors) {

  /** One changed file; plus/minus are the added/removed lines without their prefix. */
  record FileChange(String path, String oldPath, boolean renamed, String diff, List<String> plus, List<String> minus,
      int hunks) {

    int lines() {
      return plus.size() + minus.size();
    }

    String dir() {
      return path.substring(0, Math.max(path.lastIndexOf('/'), 0));
    }
  }

  /** A non-system note; path is set for a note on a diff line. */
  record Review(String path, String body) {}

  /** Builds the change set from the stored MR payload ({@code merge_request}, {@code commits}, {@code changes}, {@code discussions}). */
  static ChangeSet of(JsonNode payload, List<String> contributors) {
    List<String> commits = new ArrayList<>();
    for (JsonNode c : payload.path("commits")) {
      commits.add(c.path("id").asString());
    }
    List<FileChange> files = new ArrayList<>();
    Map<String, String> git = GitDiffSplit.of(payload); // complete, where GitLab truncated the API diff
    for (JsonNode f : payload.path("changes").path("changes")) {
      files.add(file(f, git));
    }
    List<Review> reviews = new ArrayList<>();
    for (JsonNode d : payload.path("discussions")) {
      for (JsonNode n : d.path("notes")) {
        if (!n.path("system").asBoolean()) {
          JsonNode path = n.path("position").path("new_path");
          reviews.add(new Review(path.isString() ? path.asString() : null, n.path("body").asString("")));
        }
      }
    }
    return new ChangeSet(payload.path("merge_request").path("iid").asLong(), commits, files, reviews, contributors);
  }

  private static FileChange file(JsonNode f, Map<String, String> git) {
    String path = f.path("new_path").asString();
    String diff = git.getOrDefault(path, f.path("diff").asString(""));
    List<String> plus = new ArrayList<>();
    List<String> minus = new ArrayList<>();
    int hunks = 0;
    for (String line : diff.split("\n")) {
      if (line.startsWith("@@")) {
        hunks++;
      } else if (line.startsWith("+")) {
        plus.add(line.substring(1));
      } else if (line.startsWith("-")) {
        minus.add(line.substring(1));
      }
    }
    return new FileChange(path, f.path("old_path").asString(), f.path("renamed_file").asBoolean(),
        diff, plus, minus, hunks);
  }
}
