package com.smg.evidence;

import com.smg.ai.FallbackRouter;
import com.smg.ai.FallbackService;
import com.smg.ai.PrimaryUnavailable;
import com.smg.ai.QwenException;
import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService;
import com.smg.ai.QwenService.ChatResult;
import com.smg.ai.QwenService.Message;
import com.smg.ai.TriageResult;
import com.smg.ai.TriageVerdict;
import com.smg.evidence.Budget.Plan;
import com.smg.evidence.Budget.Unit;
import com.smg.evidence.Validator.Accept;
import com.smg.evidence.Validator.Reject;
import com.smg.evidence.Validator.Verdict;
import com.smg.evidence.Validator.Versions;
import com.smg.orchestration.JobService;
import com.smg.orchestration.Lease;
import com.smg.orchestration.TaskEngine;
import com.smg.orchestration.TaskHandler;
import com.smg.orchestration.TaskSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * ANALYZE: one task per AI_ELIGIBLE extraction part. Prompts Qwen with the part's facts and numbered diff lines, then
 * validates every finding and records it as an accepted observation or a quarantined finding before completing. The
 * task fingerprint holds the part and the model, prompt and validator versions, so an analysed input is attached to,
 * never re-sent. On a primary outage semantic work waits unless the fallback is SEMANTIC_QUALIFIED: a TRIAGE_ONLY
 * fallback only yields a {@code TriageResult}, which this task never consumes, so it cannot produce a claim. With a
 * router configured and the primary unavailable the part is triaged first, by the fallback (PR-F020): SKIP and LOW_VALUE end the task without a claim, and a
 * fallback verdict is re-checked by the primary later ({@link TriageRecheckTask}). A {@code reassess:} task skips
 * triage and uses the primary only.
 *
 * <p>Context budget (T52): a part is sent as one request when it fits the primary's input budget, otherwise as several
 * requests split on line boundaries (system prompt, facts and competencies repeat in each). Every finding of every
 * request is validated against the whole part, so line citations stay valid and findings merge. A line too large for
 * a request is truncated, and a request the server still refuses for its context length is halved once; both, and a
 * request that stays refused, are listed under {@code limitations} in the task result. The batch never fails on size.
 */
@Component
@ConditionalOnProperty(prefix = "smg.ai.qwen", name = "base-url")
public class EvidenceAnalysisTask implements TaskHandler {
  public static final String TASK_TYPE = "ANALYZE";
  static final String PROMPT_VERSION = "evidence-1";
  static final Duration DEFER_FOR = Duration.ofMinutes(1);
  static final String SCHEMA_VERSION = "finding-1";
  /** Triage calls are logged under their own model config, not the analysis one. */
  static final String TRIAGE_PROMPT_VERSION = "triage-1";
  static final String TRIAGE_SCHEMA_VERSION = "verdict-1";
  static final int TRIAGE_ITEM_CHARS = 8000;
  /** Fingerprint prefix of a primary-only re-analysis (fallback reassessment or a disagreeing triage recheck). */
  static final String REASSESS = "reassess";
  static final String SYSTEM = "You review one GitLab merge request part for a developer competency assessment. Reply "
      + "with JSON only: {\"findings\":[...]} (an empty array when nothing qualifies). Each finding has exactly these "
      + "fields: objectVersionId, path, lineFrom, lineTo (new-file line numbers as listed), developerId and "
      + "contributionType (from facts.contributors, written ROLE:DEV:<developerId>), technology (a category or "
      + "technology of that file in facts.files), competencyId and taxonomyVersionId (from the competencies list), "
      + "claimType (one of " + String.join(", ", new TreeSet<>(ClaimValidators.REGISTRY.keySet())) + "), action "
      + "(the demonstrable technical action), complexityRationale, corroboration (the deterministic facts that support "
      + "it), confidence (0 to 1) and limitations. Cite only lines that show the claim; never invent ids.";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final JdbcClient jdbc;
  private final TaskEngine engine;
  private final JobService jobs;
  private final QwenService primary;
  private final Optional<FallbackRouter> router;
  private final Optional<FallbackService> fallback;
  private final Evidence evidence;
  private final Validator validator;

  EvidenceAnalysisTask(JdbcClient jdbc, TaskEngine engine, JobService jobs, QwenService primary,
      Optional<FallbackRouter> router, Optional<FallbackService> fallback, Evidence evidence) {
    this.jdbc = jdbc;
    this.engine = engine;
    this.jobs = jobs;
    this.primary = primary;
    this.router = router;
    this.fallback = fallback;
    this.evidence = evidence;
    this.validator = new Validator(jdbc, evidence);
  }

  /**
   * Subscribes the run to one shared ANALYZE task per AI_ELIGIBLE part of this extractor version, for the object
   * versions the run's own extraction handled: a run never waits for another run's parts.
   */
  public void submit(long runId, String extractorVersion, Collection<Long> versionIds) {
    long config = primary.modelConfigId(PROMPT_VERSION, SCHEMA_VERSION);
    for (long versionId : versionIds) {
      jdbc.sql("SELECT id FROM extraction_result WHERE decision = 'AI_ELIGIBLE' AND extractor_version = ? "
          + "AND object_version_id = ? ORDER BY id").params(extractorVersion, versionId).query(Long.class).list()
          .forEach(id -> jobs.submitOrAttach(runId, new TaskSpec(TASK_TYPE,
              "analyze:" + id + ":" + config + ":" + Validator.VERSION, 0, Set.of())));
    }
  }

  /**
   * Queues a primary-only ANALYZE of one part again, bypassing triage (PR-F020, DRD §7.3). The result supersedes any
   * fallback observation of the same input. False when that re-analysis was already queued.
   */
  public boolean reanalyse(long resultId) {
    long config = primary.modelConfigId(PROMPT_VERSION, SCHEMA_VERSION);
    try {
      engine.create(REASSESS + ":" + resultId + ":" + config + ":" + Validator.VERSION, TASK_TYPE, 0, Set.of());
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }

  @Override
  public String taskType() {
    return TASK_TYPE;
  }

  @Override
  public void run(Lease lease) {
    String[] key = lease.fingerprint().split(":");
    long resultId = Long.parseLong(key[1]);
    long config = Long.parseLong(key[2]);
    boolean reassess = key[0].equals(REASSESS); // primary only, triage already agreed or the fallback answered
    engine.start(lease);
    Part part = Part.load(jdbc, resultId);
    if (router.isPresent() && !reassess && !primary.available()) { // healthy primary: no extra Qwen call
      Optional<TriageResult> triage = router.get().triage(lease,
          primary.modelConfigId(TRIAGE_PROMPT_VERSION, TRIAGE_SCHEMA_VERSION),
          fallback.orElseThrow().modelConfigId(TRIAGE_PROMPT_VERSION, TRIAGE_SCHEMA_VERSION), triageItem(part));
      if (triage.isEmpty()) {
        return; // deferred by the router
      }
      TriageVerdict verdict = triage.get().verdict();
      if (verdict != TriageVerdict.ANALYSE_WITH_PRIMARY) {
        engine.beginValidation(lease);
        engine.complete(lease, "{\"triage\":\"" + verdict + "\",\"source\":\"" + triage.get().source() + "\"}");
        return;
      }
    }
    String header = header(part);
    Plan plan = plan(part, header);
    Requests requests = new Requests(lease, config, reassess, resultId, header, new ArrayList<>(plan.limitations()));
    for (List<Unit> slice : plan.slices()) {
      if (!requests.ask(slice, true)) {
        return; // deferred by the router; the task runs again from the start
      }
    }
    engine.beginValidation(lease);
    int accepted = 0;
    int reused = 0;
    int quarantined = 0;
    for (Answer answer : requests.answers) {
      Versions versions = new Versions(answer.modelConfigId(), PROMPT_VERSION, Validator.VERSION);
      JsonNode findings = Finding.findings(answer.content());
      if (findings == null) {
        evidence.quarantine(answer.attemptId(), new Reject("QUARANTINED", "SCHEMA_INVALID", "{}"), Validator.VERSION);
        quarantined++;
        continue;
      }
      for (JsonNode node : findings) {
        Verdict verdict = validator.validate(node, part, versions);
        if (verdict instanceof Accept a) {
          evidence.accept(part, a, versions);
          accepted++;
        } else if (verdict instanceof Reject r) {
          evidence.quarantine(answer.attemptId(), r, Validator.VERSION);
          quarantined++;
        } else {
          reused++;
        }
      }
    }
    engine.complete(lease, "{\"accepted\":" + accepted + ",\"reused\":" + reused + ",\"quarantined\":" + quarantined
        + (requests.limitations.isEmpty() ? "" : ",\"limitations\":" + JSON.writeValueAsString(requests.limitations))
        + "}");
  }

  /** A successful reply with the attempt that produced it (the quarantine lineage) and that attempt's model config. */
  private record Answer(String content, long attemptId, long modelConfigId) {}

  /** One run's requests: each slice of the part is one chat; a context-length refusal halves a slice once. */
  private final class Requests {
    private final Lease lease;
    private final long config;
    private final boolean reassess;
    private final long resultId;
    private final String header;
    private final List<Answer> answers = new ArrayList<>();
    private final List<String> limitations;

    Requests(Lease lease, long config, boolean reassess, long resultId, String header, List<String> limitations) {
      this.lease = lease;
      this.config = config;
      this.reassess = reassess;
      this.resultId = resultId;
      this.header = header;
      this.limitations = limitations;
    }

    /** False when the router deferred the task. */
    boolean ask(List<Unit> slice, boolean mayHalve) {
      List<Message> prompt = prompt(header, slice);
      Optional<ChatResult> reply;
      try {
        reply = router.isPresent() && !reassess
            ? router.get().semantic(lease, config,
                fallback.orElseThrow().modelConfigId(PROMPT_VERSION, SCHEMA_VERSION), prompt, checkpoint(resultId))
            : unrouted(lease, config, prompt, resultId);
      } catch (QwenException e) {
        if (e.kind() != Kind.CONTEXT_LENGTH) {
          throw e;
        }
        List<List<Unit>> halves = mayHalve ? Budget.halves(slice) : List.of();
        if (halves.isEmpty()) { // never the same oversized request again
          limitations.add("CONTEXT_LENGTH_REJECTED " + slice.size() + " lines");
          return true;
        }
        return ask(halves.get(0), false) && ask(halves.get(1), false);
      }
      if (reply.isEmpty()) {
        return false;
      }
      long[] attempt = jdbc.sql("SELECT id, model_config_id FROM task_attempt WHERE task_id = ? "
          + "AND status = 'SUCCEEDED' ORDER BY id DESC FETCH FIRST 1 ROWS ONLY").param(lease.taskId())
          .query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)}).single();
      answers.add(new Answer(reply.get().content(), attempt[0], attempt[1]));
      return true;
    }
  }

  /** No fallback configured: a primary outage or slot contention defers the task, it never spends the retry budget. */
  private Optional<ChatResult> unrouted(Lease lease, long config, List<Message> prompt, long resultId) {
    try {
      return Optional.of(primary.chat(lease.taskId(), config, prompt));
    } catch (PrimaryUnavailable | QwenException e) {
      engine.checkpoint(lease, checkpoint(resultId));
      engine.defer(lease, FallbackRouter.waitReason(e), primary.deferFor(DEFER_FOR, lease.attempt()));
      return Optional.empty();
    }
  }

  /** What triage sees: the part's facts and its new-side lines, bounded for a small model. */
  static String triageItem(Part part) {
    StringBuilder item = new StringBuilder("facts ").append(part.factsJson());
    part.files().forEach((path, file) -> {
      item.append("\nfile ").append(path);
      file.lines().values().forEach(line -> item.append('\n').append(line));
    });
    return item.substring(0, Math.min(item.length(), TRIAGE_ITEM_CHARS));
  }

  private static String checkpoint(long resultId) {
    return "{\"extractionResult\":" + resultId + "}";
  }

  /** The request part that repeats in every slice: version, facts and the active competencies. */
  String header(Part part) {
    StringBuilder user = new StringBuilder("objectVersionId ").append(part.versionId()).append("\nfacts ")
        .append(part.factsJson()).append("\ncompetencies\n");
    jdbc.sql("SELECT 'taxonomyVersionId ' || v.id || ' competencyId ' || c.id || ' ' || c.code || ' ' || c.name "
        + "FROM competency c JOIN taxonomy_version v ON v.id = c.taxonomy_version_id WHERE v.status = 'ACTIVE' "
        + "ORDER BY c.id").query(String.class).list().forEach(c -> user.append(c).append('\n'));
    return user.toString();
  }

  /** The part's requests under the primary's input budget (chat template and JSON framing are in the safety margin). */
  Plan plan(Part part, String header) {
    int room = Budget.BYTES_PER_TOKEN * primary.inputBudgetTokens() - Budget.bytes(SYSTEM) - Budget.bytes(header);
    return Budget.split(Budget.units(part), room);
  }

  /** System contract plus the header and the slice's numbered new-side lines. */
  static List<Message> prompt(String header, List<Unit> slice) {
    return List.of(new Message("system", SYSTEM), new Message("user", header + Budget.render(slice)));
  }
}
