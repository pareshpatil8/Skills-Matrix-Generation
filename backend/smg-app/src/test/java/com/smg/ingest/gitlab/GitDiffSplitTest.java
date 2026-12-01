package com.smg.ingest.gitlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class GitDiffSplitTest {
  static final String DIFF = String.join("\n",
      "diff --git a/A.java b/A.java",
      "index 111..222 100644",
      "--- a/A.java",
      "+++ b/A.java",
      "@@ -1 +1,2 @@",
      " x",
      "+++ b/evil",
      "diff --git a/new.txt b/new.txt",
      "new file mode 100644",
      "--- /dev/null",
      "+++ b/new.txt",
      "@@ -0,0 +1 @@",
      "+n",
      "diff --git a/gone.txt b/gone.txt",
      "deleted file mode 100644",
      "--- a/gone.txt",
      "+++ /dev/null",
      "@@ -1 +0,0 @@",
      "-g",
      "diff --git a/old name.txt b/new name.txt",
      "similarity index 90%",
      "rename from old name.txt",
      "rename to new name.txt",
      "--- a/old name.txt",
      "+++ b/new name.txt",
      "@@ -1 +1 @@",
      "-a",
      "+b",
      "diff --git a/moved.txt b/moved2.txt",
      "similarity index 100%",
      "rename from moved.txt",
      "rename to moved2.txt",
      "diff --git a/img.png b/img.png",
      "index 1..2 100644",
      "Binary files a/img.png and b/img.png differ",
      "diff --git a/run.sh b/run.sh",
      "old mode 100644",
      "new mode 100755",
      "");

  @Test
  void splitsPerNewPathFromTheFirstHunk() {
    var files = GitDiffSplit.byNewPath("warning: ignored\n" + DIFF);
    assertThat(files.keySet()).containsExactly("A.java", "new.txt", "gone.txt", "new name.txt", "moved2.txt", "img.png",
        "run.sh");
    assertThat(files.get("A.java")).isEqualTo("@@ -1 +1,2 @@\n x\n+++ b/evil");
    assertThat(files.get("new.txt")).isEqualTo("@@ -0,0 +1 @@\n+n");
    assertThat(files.get("gone.txt")).isEqualTo("@@ -1 +0,0 @@\n-g");
    assertThat(files.get("new name.txt")).isEqualTo("@@ -1 +1 @@\n-a\n+b");
    assertThat(files.get("moved2.txt")).isEmpty();
    assertThat(files.get("img.png")).isEqualTo("Binary files a/img.png and b/img.png differ");
    assertThat(files.get("run.sh")).isEmpty();
  }

  @Test
  void emptyAndHeaderlessInputGiveNoFiles() {
    assertThat(GitDiffSplit.byNewPath("")).isEmpty();
    assertThat(GitDiffSplit.byNewPath("nothing here\nat all")).isEmpty();
  }

  @Test
  void aPayloadWithoutAStringGitDiffHasNoSplit() {
    var json = JsonMapper.builder().build();
    assertThat(GitDiffSplit.of(json.readTree("{}"))).isEmpty();
    assertThat(GitDiffSplit.of(json.readTree("{\"git_diff\":null}"))).isEmpty();
    assertThat(GitDiffSplit.of(json.readTree("{\"git_diff\":\"diff --git a/x b/x\\n@@ -1 +1 @@\\n+y\"}")))
        .containsEntry("x", "@@ -1 +1 @@\n+y");
    assertThat(List.of(GitDiffSplit.of(json.readTree("{\"git_diff\":\"diff --git a/x b/x\"}")).get("x"))).containsExactly("");
  }
}
