package com.smg.orchestration;

import static com.smg.orchestration.TaskState.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class TaskStateTest {
  @Test
  void onlyDocumentedTransitionsAreAllowed() {
    Map<TaskState, Set<TaskState>> expected = Map.of(
        PENDING, EnumSet.of(READY),
        READY, EnumSet.of(LEASED),
        RETRY_WAIT, EnumSet.of(LEASED),
        LEASED, EnumSet.of(RUNNING, READY, RETRY_WAIT, FAILED_TERMINAL),
        RUNNING, EnumSet.of(VALIDATING, READY, RETRY_WAIT, FAILED_TERMINAL),
        VALIDATING, EnumSet.of(SUCCEEDED, READY, RETRY_WAIT, FAILED_TERMINAL));
    for (TaskState from : values()) {
      Set<TaskState> allowed = Arrays.stream(values()).filter(from::canMoveTo).collect(Collectors.toSet());
      assertThat(allowed).as(from.name()).isEqualTo(expected.getOrDefault(from, Set.of()));
    }
  }
}
