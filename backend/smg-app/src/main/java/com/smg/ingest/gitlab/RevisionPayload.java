package com.smg.ingest.gitlab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Bounds what one merge-request revision stores in {@code payload_json} (DRD §5.3, R2 #9). {@link #slim} keeps only the
 * fields the readers use (extraction, attribution, evidence, the git-diff task); the fingerprint is still computed by
 * the caller over the full content. {@link #cap} then drops, in a fixed order, the parts the readers can live without
 * until the payload fits; the caller records that in {@code diff_complete}.
 */
public interface RevisionPayload {
  String CAPPED_REASON = "payload capped by smg.gitlab.max-revision-payload-bytes";
  int MIN_CAP = 1024;
  int DEFAULT_CAP = 2 * 1024 * 1024;
  JsonMapper JSON = JsonMapper.builder().build();

  /** The stored form of a payload and whether {@link #cap} had to cut it. */
  public record Stored(String json, boolean capped) {}

  /** Rejects a cap too small to hold even the merge request itself. */
  static void checkCap(int maxBytes) {
    if (maxBytes < MIN_CAP) {
      throw new IllegalArgumentException("smg.gitlab.max-revision-payload-bytes must be at least " + MIN_CAP);
    }
  }

  /** The reader-relevant subset of a collected MR payload; a part GitLab denied (JSON null) stays as it is. */
  public static ObjectNode slim(JsonNode full) {
    ObjectNode out = JSON.createObjectNode();
    out.set("merge_request", pick(full.path("merge_request"), "id", "iid", "state", "squash", "author", "merge_user",
        "merged_by", "diff_refs"));
    out.set("commits", each(full.path("commits"), c -> pick(c, "id", "message", "author_name", "author_email",
        "committer_name", "committer_email", "created_at")));
    JsonNode changes = full.path("changes");
    JsonNode slimChanges = pick(changes, "diff_refs");
    if (slimChanges instanceof ObjectNode o) {
      o.set("changes", each(changes.path("changes"), f -> pick(f, "new_path", "old_path", "renamed_file", "diff")));
    }
    out.set("changes", slimChanges);
    out.set("discussions", each(full.path("discussions"), d -> {
      ObjectNode discussion = JSON.createObjectNode();
      discussion.set("notes", each(d.path("notes"), RevisionPayload::note));
      return discussion;
    }));
    JsonNode approvals = full.path("approvals");
    JsonNode slimApprovals = pick(approvals, "approved_by");
    if (slimApprovals instanceof ObjectNode o) {
      o.set("approved_by", each(approvals.path("approved_by"), a -> pick(a, "user")));
    }
    out.set("approvals", slimApprovals);
    return out;
  }

  /**
   * Cuts the payload to at most {@code maxBytes} UTF-8 bytes: per-file API diffs last file first, then the complete
   * git diff, then discussions, commits and finally the file list. Deterministic: same input, same output.
   */
  public static Stored cap(ObjectNode payload, int maxBytes) {
    List<Runnable> cuts = new ArrayList<>();
    JsonNode files = payload.path("changes").path("changes");
    for (int i = files.size() - 1; i >= 0; i--) {
      if (files.get(i) instanceof ObjectNode file) {
        cuts.add(() -> file.remove("diff"));
      }
    }
    cuts.add(() -> payload.remove("git_diff"));
    cuts.add(() -> payload.set("discussions", JSON.createArrayNode()));
    cuts.add(() -> payload.set("commits", JSON.createArrayNode()));
    cuts.add(() -> payload.remove("changes"));
    int applied = 0;
    while (applied < cuts.size() && bytes(payload) > maxBytes) {
      cuts.get(applied++).run();
    }
    return new Stored(payload.toString(), applied > 0);
  }

  private static int bytes(JsonNode node) {
    return node.toString().getBytes(StandardCharsets.UTF_8).length;
  }

  private static JsonNode note(JsonNode n) {
    JsonNode out = pick(n, "system", "author", "body");
    if (out instanceof ObjectNode o && n.has("position")) {
      o.set("position", pick(n.path("position"), "new_path"));
    }
    return out;
  }

  /** Copies the listed fields that exist; a non-object is returned unchanged (an absent part becomes JSON null). */
  private static JsonNode pick(JsonNode source, String... fields) {
    if (!source.isObject()) {
      return source.isMissingNode() ? JSON.nullNode() : source;
    }
    ObjectNode out = JSON.createObjectNode();
    for (String f : fields) {
      if (source.has(f)) {
        out.set(f, source.get(f));
      }
    }
    return out;
  }

  private static JsonNode each(JsonNode source, UnaryOperator<JsonNode> keep) {
    ArrayNode out = JSON.createArrayNode();
    source.forEach(e -> out.add(keep.apply(e)));
    return source.isArray() ? out : source;
  }
}
