package com.smg.extract;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** T50: the extractor reads the MR diff files of every supported GitLab major, whatever optional keys they carry. */
class ChangeSetMajorsTest {
  static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void everyMajorsDiffFilesGiveTheSameChangeSet() throws Exception {
    for (int major = 16; major <= 19; major++) {
      ObjectNode payload = JSON.createObjectNode();
      payload.putObject("changes").set("changes",
          JSON.readTree(Files.readString(Path.of("../../contracts/gitlab/majors/" + major + "/mr-diffs.json"))));
      ChangeSet set = ChangeSet.of(payload, List.of());
      assertThat(set.files()).as("major " + major).hasSize(2);
      assertThat(set.files().get(1).path()).isEqualTo("VERSION");
      assertThat(set.files().get(1).plus()).containsExactly("1.9.8");
    }
  }
}
