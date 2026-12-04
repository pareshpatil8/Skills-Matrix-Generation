package com.smg.evidence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.smg.ai.FallbackProperties;
import com.smg.ai.PrimaryUnavailable;
import com.smg.ai.QwenException;
import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import com.smg.assessment.TestRuns;
import com.smg.audit.AuditService;
import com.smg.evidence.Budget.Unit;
import com.smg.orchestration.EngineFixture;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** T52: the 235k-token context budget: request splitting, merging, truncation and context-length answers. */
class ContextBudgetTest {
  /** One database, engine and task; every chat is recorded and answered by {@code model}. */
  final class Rig implements AutoCloseable {
    final EvidenceDb db = new EvidenceDb();
    final TaskEngine engine = EngineFixture.engine(db.ds, Clock.systemUTC());
    final QwenService primary = mock(QwenService.class);
    final EvidenceAnalysisTask task = new EvidenceAnalysisTask(db.jdbc, engine,
        new JobService(db.ds, db.txm, engine, mock(AuditService.class)), primary, Optional.empty(), Optional.empty(),
        db.evidence);
    final List<String> prompts = new ArrayList<>();
    final List<Long> attempts = new ArrayList<>();
    Lease lease;

    Rig() {
      TestRuns.create(db.jdbc, 7);
      when(primary.modelConfigId("evidence-1", "finding-1")).thenReturn(db.config);
      when(primary.deferFor(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt()))
          .thenAnswer(i -> i.getArgument(0));
    }

    /** Bytes the prompt keeps for lines, to within 2 bytes, once the budget is set from {@code room}. */
    int budgetForRoom(int room) {
      Part part = db.part();
      int fixed = Budget.bytes(EvidenceAnalysisTask.SYSTEM) + Budget.bytes(task.header(part));
      return (fixed + room + 2) / 3;
    }

    int linesBytes() {
      return Budget.bytes(Budget.render(Budget.units(db.part())));
    }

    /** Every chat records its user prompt and a SUCCEEDED attempt, then answers {@code answer(userPrompt)}. */
    void model(Function<String, String> answer) {
      when(primary.chat(anyLong(), eq(db.config), anyList())).thenAnswer(i -> {
        List<Message> messages = i.getArgument(2);
        prompts.add(messages.get(1).content());
        attempts.add(db.attempt(i.getArgument(0), db.config));
        return new ChatResult(answer.apply(messages.get(1).content()), "qwen", 1, 1);
      });
    }

    String run(int budgetTokens) {
      when(primary.inputBudgetTokens()).thenReturn(budgetTokens);
      task.submit(7, "x1", db.versions());
      lease = engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
      task.run(lease);
      return db.jdbc.sql("SELECT state || ' ' || COALESCE(result_json, '-') FROM analysis_task WHERE id = ?")
          .param(lease.taskId()).query(String.class).single();
    }

    String state() {
      return db.jdbc.sql("SELECT state || ' ' || COALESCE(deferred_reason, '-') FROM analysis_task WHERE id = ?")
          .param(lease.taskId()).query(String.class).single();
    }

    List<String> observations() {
      return db.jdbc.sql("SELECT claim_type || ' ' || input_fingerprint FROM technical_observation ORDER BY 1")
          .query(String.class).list();
    }

    @Override
    public void close() {
      db.close();
    }
  }

  final Rig rig = new Rig();

  @AfterEach
  void close() {
    rig.close();
  }

  static String findings(ObjectNode... findings) {
    return "{\"findings\":" + List.of(findings) + "}";
  }

  static QwenException contextLength() {
    QwenException e = mock(QwenException.class);
    when(e.kind()).thenReturn(Kind.CONTEXT_LENGTH);
    return e;
  }

  @Test
  void aPartAboutThreeTimesTheBudgetIsSentInRequestsThatEachFit() {
    int budget = rig.budgetForRoom(rig.linesBytes() / 3);
    rig.model(p -> findings(rig.db.finding()));
    String result = rig.run(budget);
    List<Unit> units = Budget.units(rig.db.part());
    int expected = Budget.split(units, 3 * budget - Budget.bytes(EvidenceAnalysisTask.SYSTEM)
        - Budget.bytes(rig.task.header(rig.db.part()))).slices().size();
    assertThat(expected).isGreaterThanOrEqualTo(3);
    assertThat(rig.prompts).hasSize(expected);
    assertThat(rig.prompts).allSatisfy(p -> assertThat(Budget.tokens(EvidenceAnalysisTask.SYSTEM + p))
        .isLessThanOrEqualTo(budget));
    assertThat(units).allSatisfy(u -> assertThat(rig.prompts).filteredOn(p -> p.contains(u.line() + " " + u.text()
        + "\n")).hasSize(1)); // every line is sent exactly once
    assertThat(rig.prompts).allSatisfy(p -> assertThat(p).startsWith("objectVersionId " + rig.db.version + "\nfacts ")
        .contains("\ncompetencies\ntaxonomyVersionId ")); // header repeats
    assertThat(result).isEqualTo("SUCCEEDED {\"accepted\":1,\"reused\":" + (expected - 1) + ",\"quarantined\":0}");
  }

  @Test
  void mergedFindingsEqualThoseOfASingleFittingRequest() {
    rig.model(p -> p.contains("2 +  String q") ? findings(rig.db.finding()) : findings());
    String single = rig.run(235_000 - 2048 - 11_750);
    assertThat(rig.prompts).hasSize(1);
    assertThat(single).isEqualTo("SUCCEEDED {\"accepted\":1,\"reused\":0,\"quarantined\":0}");
    try (Rig split = new Rig()) {
      split.model(p -> p.contains("2 +  String q") ? findings(split.db.finding()) : findings());
      String merged = split.run(split.budgetForRoom(split.linesBytes() / 3));
      assertThat(split.prompts).hasSizeGreaterThan(2);
      assertThat(merged).isEqualTo(single);
      assertThat(split.observations()).isEqualTo(rig.observations()).hasSize(1);
    }
  }

  @Test
  void aFindingOutsideTheRequestsLinesIsStillValidatedAgainstTheWholePart() {
    // the model cites SOURCE lines 1-2 from a request that shows only line 4: validated against the full part, accepted
    rig.model(p -> p.contains("commitSync") ? findings(rig.db.finding()) : findings());
    assertThat(rig.run(rig.budgetForRoom(rig.linesBytes() / 3))).isEqualTo(
        "SUCCEEDED {\"accepted\":1,\"reused\":0,\"quarantined\":0}");
  }

  @Test
  void quarantineKeepsTheLineageOfTheRequestThatProducedIt() {
    rig.model(p -> p.contains("commitSync") ? "not json" : findings());
    String result = rig.run(rig.budgetForRoom(rig.linesBytes() / 3));
    assertThat(result).isEqualTo("SUCCEEDED {\"accepted\":0,\"reused\":0,\"quarantined\":1}");
    int answered = rig.prompts.indexOf(rig.prompts.stream().filter(p -> p.contains("commitSync")).findFirst()
        .orElseThrow());
    assertThat(answered).isLessThan(rig.prompts.size() - 1); // a later request exists, so "last attempt" would be wrong
    assertThat(rig.db.jdbc.sql("SELECT attempt_id FROM quarantined_finding").query(Long.class).single())
        .isEqualTo(rig.attempts.get(answered));
  }

  @Test
  void aLineTooLargeForARequestIsTruncatedAndRecordedNeverFailing() {
    rig.model(p -> findings());
    String result = rig.run(rig.budgetForRoom(40));
    assertThat(result).startsWith("SUCCEEDED {\"accepted\":0,\"reused\":0,\"quarantined\":0,\"limitations\":[\"TRUNCATED_LINE "
        + EvidenceDb.SOURCE + ":1\",").endsWith("\"]}").contains("\"TRUNCATED_LINE " + EvidenceDb.CONFIG + ":2\"");
    assertThat(rig.prompts).hasSize(10);
  }

  @Test
  void noRoomForAnyLineSendsNothingAndRecordsIt() {
    rig.model(p -> findings(rig.db.finding()));
    assertThat(rig.run(1)).isEqualTo(
        "SUCCEEDED {\"accepted\":0,\"reused\":0,\"quarantined\":0,\"limitations\":[\"NO_ROOM_FOR_LINES\"]}");
    assertThat(rig.prompts).isEmpty();
  }

  @Test
  void aContextLengthAnswerHalvesTheRequestOnceAndNeverResendsIt() {
    int[] calls = {0};
    when(rig.primary.chat(anyLong(), eq(rig.db.config), anyList())).thenAnswer(i -> {
      List<Message> messages = i.getArgument(2);
      rig.prompts.add(messages.get(1).content());
      if (calls[0]++ == 0) {
        throw contextLength();
      }
      rig.db.attempt(i.getArgument(0), rig.db.config);
      return new ChatResult(findings(rig.db.finding()), "qwen", 1, 1);
    });
    String result = rig.run(235_000 - 2048 - 11_750);
    assertThat(rig.prompts).hasSize(3).doesNotHaveDuplicates();
    List<Unit> units = Budget.units(rig.db.part());
    assertThat(rig.prompts.get(1)).endsWith(Budget.render(units.subList(0, 5)));
    assertThat(rig.prompts.get(2)).endsWith(Budget.render(units.subList(5, 10)));
    assertThat(result).isEqualTo("SUCCEEDED {\"accepted\":1,\"reused\":1,\"quarantined\":0}");
  }

  @Test
  void aHalfThatIsStillTooLargeIsRecordedAndTheBatchContinues() {
    rig.model(p -> {
      throw contextLength();
    });
    String result = rig.run(235_000 - 2048 - 11_750);
    assertThat(rig.prompts).hasSize(3); // the whole part, then its two halves: nothing is sent twice
    assertThat(result).isEqualTo("SUCCEEDED {\"accepted\":0,\"reused\":0,\"quarantined\":0,\"limitations\":"
        + "[\"CONTEXT_LENGTH_REJECTED 5 lines\",\"CONTEXT_LENGTH_REJECTED 5 lines\"]}");
  }

  @Test
  void aSingleLineRequestThatIsRefusedIsRecordedWithoutASecondTry() {
    rig.model(p -> {
      if (p.contains("3 +  String bad")) {
        throw contextLength();
      }
      return findings();
    });
    String result = rig.run(rig.budgetForRoom(100));
    assertThat(result).isEqualTo("SUCCEEDED {\"accepted\":0,\"reused\":0,\"quarantined\":0,\"limitations\":"
        + "[\"CONTEXT_LENGTH_REJECTED 1 lines\"]}");
    assertThat(rig.prompts).filteredOn(p -> p.contains("3 +  String bad")).hasSize(1);
  }

  @Test
  void aDeferralWhileAskingTheSecondHalfDefersTheWholeTask() {
    int[] calls = {0};
    when(rig.primary.chat(anyLong(), eq(rig.db.config), anyList())).thenAnswer(i -> {
      switch (calls[0]++) {
        case 0 -> throw contextLength();
        case 1 -> {
          rig.db.attempt(i.getArgument(0), rig.db.config);
          return new ChatResult(findings(rig.db.finding()), "qwen", 1, 1);
        }
        default -> throw mock(PrimaryUnavailable.class);
      }
    });
    rig.run(235_000 - 2048 - 11_750);
    assertThat(rig.state()).isEqualTo("RETRY_WAIT PRIMARY_UNAVAILABLE BREAKER_OPEN");
    assertThat(rig.db.count("technical_observation")).isZero();
    verify(rig.primary, times(3)).chat(anyLong(), anyLong(), anyList());
  }

  @Test
  void aDeferralWhileAskingTheFirstHalfStopsBeforeTheSecond() {
    int[] calls = {0};
    when(rig.primary.chat(anyLong(), eq(rig.db.config), anyList())).thenAnswer(i -> {
      throw calls[0]++ == 0 ? contextLength() : mock(PrimaryUnavailable.class);
    });
    rig.run(235_000 - 2048 - 11_750);
    assertThat(rig.state()).isEqualTo("RETRY_WAIT PRIMARY_UNAVAILABLE BREAKER_OPEN");
    verify(rig.primary, times(2)).chat(anyLong(), anyLong(), anyList());
  }

  @Test
  void anotherNonRetryableFailureStillPropagatesFromAnySlice() {
    QwenException rejected = mock(QwenException.class);
    when(rejected.kind()).thenReturn(Kind.REJECTED);
    rig.model(p -> {
      throw rejected;
    });
    when(rig.primary.inputBudgetTokens()).thenReturn(235_000);
    rig.task.submit(7, "x1", rig.db.versions());
    Lease lease = rig.engine.claimNext("w", Duration.ofMinutes(5)).orElseThrow();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> rig.task.run(lease)).isSameAs(rejected);
    assertThat(rig.prompts).hasSize(1);
  }

  @Test
  void theTriageItemStaysInsideTheFallbackBudgetEvenForFourByteCharacters() {
    FallbackProperties fallback = new FallbackProperties("http://localhost:8081", "tiny",
        FallbackProperties.Authority.TRIAGE_ONLY, Duration.ofSeconds(5), Duration.ofMinutes(5), 256, 1,
        Duration.ofMinutes(1), Duration.ofMinutes(1), FallbackProperties.DEFAULT_CONTEXT_WINDOW);
    Part p = rig.db.part();
    Part big = new Part(p.resultId(), p.versionId(), p.extractorVersion(), p.inputFingerprint(), p.factsJson(),
        java.util.Map.of("a", new Part.FileFacts(java.util.Set.of(), java.util.Map.of(1, "😀".repeat(50_000)))),
        p.projectRef(), p.externalId(), p.revision());
    String item = EvidenceAnalysisTask.triageItem(big);
    assertThat(item).hasSize(EvidenceAnalysisTask.TRIAGE_ITEM_CHARS);
    // 1000 tokens cover the triage system prompt and framing
    assertThat(Budget.tokens(item) + 1000).isLessThanOrEqualTo(fallback.inputBudget());
  }
}
