package com.smg.extract;

import static org.assertj.core.api.Assertions.assertThat;

import com.smg.ingest.gitlab.RevisionPayload;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** T42: a trimmed revision gives the extractor the same change set as the full (legacy) payload. */
class ChangeSetTrimmedPayloadTest {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final Path CONTRACTS = Path.of("../../contracts/gitlab");

  static JsonNode fixture(String name) throws Exception {
    return JSON.readTree(Files.readString(CONTRACTS.resolve(name)));
  }

  @Test
  void trimmedAndLegacyPayloadsGiveTheSameChangeSet() throws Exception {
    ObjectNode full = JSON.createObjectNode();
    full.set("merge_request", ((ObjectNode) fixture("mr-list.json").get(0)).put("iid", 7).put("description", "DROP"));
    full.set("commits", fixture("mr-commits.json"));
    full.set("changes", fixture("mr-changes.json"));
    full.set("discussions", fixture("mr-discussions.json"));
    full.set("approvals", fixture("mr-approvals-ce.json"));
    JsonNode trimmed = RevisionPayload.slim(full);

    ChangeSet legacy = ChangeSet.of(full, List.of("AUTHOR:a"));
    ChangeSet slim = ChangeSet.of(trimmed, List.of("AUTHOR:a"));
    assertThat(legacy.files()).isNotEmpty();
    assertThat(legacy.commits()).isNotEmpty();
    assertThat(legacy.reviews()).isNotEmpty();
    assertThat(slim).isEqualTo(legacy);
    assertThat(slim.mergeRequestIid()).isEqualTo(7);
    assertThat(trimmed.toString().length()).isLessThan(full.toString().length());
  }
}
