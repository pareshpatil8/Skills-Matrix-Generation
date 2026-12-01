package com.smg.extract;

import static com.smg.extract.ExtractDb.file;
import static com.smg.extract.ExtractDb.mr;
import static com.smg.extract.ExtractDb.note;
import static org.assertj.core.api.Assertions.assertThat;

import com.smg.extract.ChangeSet.FileChange;
import com.smg.extract.ChangeSet.Review;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The change set keeps the MR, commits, per-file hunks, reviews and contributors. */
class ChangeSetTest {

  @Test
  void buildsFromThePayload() {
    var p = mr(List.of(file("a/b/C.java", "@@ -1,2 +1,2 @@\n ctx\n-old\n+new\n+more\n\\ No newline at end of file\n@@ -9 +9 @@\n--- sql"),
        file("D.java", "").put("old_path", "E.java").put("renamed_file", true)),
        note("general", null, false), note("on line", "a/b/C.java", false), note("merged", null, true));
    p.withArray("discussions").get(0).withArray("notes").addObject().put("system", false);
    ChangeSet cs = ChangeSet.of(p, List.of("AUTHOR:EMAIL:a@x"));
    assertThat(cs.mergeRequestIid()).isEqualTo(7);
    assertThat(cs.commits()).containsExactly("c1");
    assertThat(cs.contributors()).containsExactly("AUTHOR:EMAIL:a@x");
    FileChange c = cs.files().get(0);
    assertThat(c.plus()).containsExactly("new", "more");
    assertThat(c.minus()).containsExactly("old", "-- sql");
    assertThat(c.hunks()).isEqualTo(2);
    assertThat(c.lines()).isEqualTo(4);
    assertThat(c.dir()).isEqualTo("a/b");
    assertThat(c.renamed()).isFalse();
    FileChange d = cs.files().get(1);
    assertThat(d.dir()).isEmpty();
    assertThat(d.oldPath()).isEqualTo("E.java");
    assertThat(d.renamed()).isTrue();
    assertThat(d.lines()).isZero();
    assertThat(cs.reviews()).containsExactly(new Review(null, "general"), new Review("a/b/C.java", "on line"),
        new Review(null, ""));
  }

  @Test
  void unavailableChangesGiveNoFiles() {
    var p = mr(List.of());
    p.putNull("changes");
    assertThat(ChangeSet.of(p, List.of()).files()).isEmpty();
  }
}
