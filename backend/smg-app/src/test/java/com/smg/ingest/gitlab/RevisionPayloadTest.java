package com.smg.ingest.gitlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.smg.ingest.gitlab.RevisionPayload.Stored;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class RevisionPayloadTest {
  static final JsonMapper JSON = JsonMapper.builder().build();

  static ObjectNode full() {
    return (ObjectNode) JSON.readTree("""
        {"merge_request":{"id":9,"iid":3,"state":"merged","squash":true,"description":"DROP","labels":["DROP"],
           "author":{"id":1,"username":"a"},"merge_user":{"id":2},"merged_by":{"id":2},"diff_refs":{"base_sha":"b"}},
         "commits":[{"id":"c1","message":"m","author_name":"n","author_email":"e","committer_name":"cn",
           "committer_email":"ce","created_at":"t","stats":"DROP"}],
         "changes":{"overflow":true,"diff_refs":{"head_sha":"h"},"changes":[
           {"new_path":"a","old_path":"o","renamed_file":true,"diff":"@@ -1 +1 @@\\n+a","too_large":false},
           {"new_path":"b","old_path":"b","renamed_file":false,"diff":"@@ -1 +1 @@\\n+b","collapsed":false}]},
         "discussions":[{"id":"d","individual_note":true,"notes":[
           {"system":false,"author":{"id":5},"body":"review","type":"DROP","position":{"new_path":"a","x":"DROP"}},
           {"system":true,"author":{"id":6},"body":"merged"}]}],
         "approvals":{"approved":true,"approved_by":[{"user":{"id":7},"approved_at":"DROP"}]}}""");
  }

  static int bytes(JsonNode n) {
    return n.toString().getBytes(StandardCharsets.UTF_8).length;
  }

  @Test
  void slimKeepsExactlyWhatReadersUse() {
    assertThat(RevisionPayload.slim(full()).toString()).isEqualTo(JSON.readTree("""
        {"merge_request":{"id":9,"iid":3,"state":"merged","squash":true,
           "author":{"id":1,"username":"a"},"merge_user":{"id":2},"merged_by":{"id":2},"diff_refs":{"base_sha":"b"}},
         "commits":[{"id":"c1","message":"m","author_name":"n","author_email":"e","committer_name":"cn",
           "committer_email":"ce","created_at":"t"}],
         "changes":{"diff_refs":{"head_sha":"h"},"changes":[
           {"new_path":"a","old_path":"o","renamed_file":true,"diff":"@@ -1 +1 @@\\n+a"},
           {"new_path":"b","old_path":"b","renamed_file":false,"diff":"@@ -1 +1 @@\\n+b"}]},
         "discussions":[{"notes":[
           {"system":false,"author":{"id":5},"body":"review","position":{"new_path":"a"}},
           {"system":true,"author":{"id":6},"body":"merged"}]}],
         "approvals":{"approved_by":[{"user":{"id":7}}]}}""").toString());
  }

  @Test
  void deniedOrAbsentPartsBecomeJsonNull() {
    ObjectNode denied = (ObjectNode) JSON.readTree(
        "{\"commits\":null,\"changes\":null,\"discussions\":null,\"approvals\":null}");
    assertThat(RevisionPayload.slim(denied).toString()).isEqualTo(
        "{\"merge_request\":null,\"commits\":null,\"changes\":null,\"discussions\":null,\"approvals\":null}");
    // an object without the nested list, a note without position and an object without the optional fields
    ObjectNode sparse = (ObjectNode) JSON.readTree("{\"merge_request\":{},\"commits\":[{}],\"changes\":{},"
        + "\"discussions\":[{}, {\"notes\":[{}]}],\"approvals\":{}}");
    assertThat(RevisionPayload.slim(sparse).toString()).isEqualTo("{\"merge_request\":{},\"commits\":[{}],"
        + "\"changes\":{\"changes\":null},\"discussions\":[{\"notes\":null},{\"notes\":[{}]}],"
        + "\"approvals\":{\"approved_by\":null}}");
  }

  @Test
  void aPayloadWithinTheCapIsUntouched() {
    ObjectNode p = RevisionPayload.slim(full());
    String before = p.toString();
    Stored s = RevisionPayload.cap(p, bytes(p)); // exactly at the cap fits
    assertThat(s.capped()).isFalse();
    assertThat(s.json()).isEqualTo(before);
  }

  @Test
  void overTheCapTheCutsComeInAFixedOrderAndStopAsSoonAsItFits() {
    ObjectNode p = RevisionPayload.slim(full());
    p.put("git_diff", "diff --git a/a b/a");
    ObjectNode step = p.deepCopy();
    int cap = bytes(p) - 1;
    // 1: the last file's API diff goes first, the first file keeps its own
    ((ObjectNode) step.get("changes").get("changes").get(1)).remove("diff");
    assertThat(bytes(step)).isLessThanOrEqualTo(cap);
    assertThat(RevisionPayload.cap(p.deepCopy(), cap)).isEqualTo(new Stored(step.toString(), true));
    // 2: then the first file's
    cap = bytes(step) - 1;
    ((ObjectNode) step.get("changes").get("changes").get(0)).remove("diff");
    assertThat(RevisionPayload.cap(p.deepCopy(), cap)).isEqualTo(new Stored(step.toString(), true));
    // 3: then the git diff, 4: discussions, 5: commits, 6: the file list
    for (String part : new String[] {"git_diff", "discussions", "commits", "changes"}) {
      cap = bytes(step) - 1;
      if (part.equals("git_diff")) {
        step.remove(part);
      } else if (part.equals("changes")) {
        step.remove(part);
      } else {
        step.set(part, JSON.createArrayNode());
      }
      assertThat(RevisionPayload.cap(p.deepCopy(), cap)).as(part).isEqualTo(new Stored(step.toString(), true));
    }
    // nothing left to cut: the hard floor is the merge request itself, still returned and flagged
    Stored floor = RevisionPayload.cap(p.deepCopy(), 1);
    assertThat(floor).isEqualTo(new Stored(step.toString(), true));
    assertThat(floor.json()).contains("\"merge_request\"").doesNotContain("git_diff", "\"changes\":");
  }

  @Test
  void theCapCountsUtf8BytesNotCharacters() {
    ObjectNode p = (ObjectNode) JSON.readTree("{\"git_diff\":\"äää\"}");
    assertThat(p.toString().length()).isLessThan(bytes(p));
    assertThat(RevisionPayload.cap(p.deepCopy(), p.toString().length()).capped()).isTrue();
    assertThat(RevisionPayload.cap(p.deepCopy(), bytes(p)).capped()).isFalse();
  }

  @Test
  void capIsDeterministic() {
    ObjectNode p = RevisionPayload.slim(full());
    assertThat(RevisionPayload.cap(p.deepCopy(), 200)).isEqualTo(RevisionPayload.cap(p.deepCopy(), 200));
  }

  @Test
  void aCapTooSmallForTheMergeRequestIsRejected() {
    assertThatThrownBy(() -> RevisionPayload.checkCap(RevisionPayload.MIN_CAP - 1))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least 1024");
    RevisionPayload.checkCap(RevisionPayload.MIN_CAP);
  }

  @Test
  void nonObjectNotesAndFilesAreTolerated() {
    ObjectNode odd = (ObjectNode) JSON.readTree("{\"merge_request\":{},\"commits\":[],"
        + "\"changes\":{\"changes\":[\"x\",{\"diff\":\"d\"}]},\"discussions\":[{\"notes\":[\"n\"]}],\"approvals\":{}}");
    assertThat(RevisionPayload.slim(odd).path("discussions").get(0).path("notes").get(0).asString()).isEqualTo("n");
    Stored s = RevisionPayload.cap(odd, 1);
    assertThat(s.capped()).isTrue();
    assertThat(s.json()).doesNotContain("\"d\"");
  }
}
