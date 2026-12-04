package com.smg.ai;

import com.smg.ai.QwenException.Kind;
import com.smg.ai.QwenService.ChatResult;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * DEP-04 benchmark of the CPU fallback: sends the labelled triage cases one by one, measures latency and agreement
 * with the labels and writes a JSON report (no case text, no prompts). Standalone: it needs no database.
 * <pre>java -cp smg-app.jar -Dloader.main=com.smg.ai.FallbackBenchmark org.springframework.boot.loader.launch.PropertiesLauncher
 *   --base-url=http://localhost:8081 --model=NAME [--cases=contracts/fallback/triage-cases.json] [--out=env-results]
 *   [--server-pid=PID]</pre>
 * Env SMG_FALLBACK_API_KEY is sent as a bearer token when set. The JVM exits non-zero when no report was written.
 */
public final class FallbackBenchmark {
  record Case(String id, String text, TriageVerdict expected) {}

  record CaseResult(String id, String expected, String actual, boolean agree, long latencyMs, String error) {}

  record Latency(long p50, long p95, long max) {}

  record Report(String model, String baseUrl, String startedAt, int cases, int errors, double agreement,
      Latency latencyMs, Long peakRssKb, List<CaseResult> results) {}

  private static final JsonMapper JSON = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
  private static final String DEFAULT_CASES = "contracts/fallback/triage-cases.json";
  private static final String USAGE = "usage: --base-url=URL --model=NAME [--cases=FILE] [--out=DIR] [--server-pid=PID]";

  public static void main(String[] args) {
    // An uncaught exception ends the JVM with a non-zero status (and exiting here would make this untestable).
    if (execute(args, System.getenv(), System.out, Clock.systemUTC(), System::nanoTime) != 0) {
      throw new IllegalStateException("fallback benchmark did not complete; see the message above");
    }
  }

  static int execute(String[] args, Map<String, String> env, PrintStream out, Clock clock, LongSupplier nanos) {
    try {
      Map<String, String> opts = options(args);
      if (!opts.containsKey("base-url") || !opts.containsKey("model")) {
        out.println(USAGE);
        return 2;
      }
      FallbackProperties props = new FallbackProperties(opts.get("base-url"), opts.get("model"),
          FallbackProperties.Authority.TRIAGE_ONLY, java.time.Duration.ofSeconds(5), java.time.Duration.ofMinutes(5),
          256, 1, java.time.Duration.ofMinutes(1), java.time.Duration.ofMinutes(1),
          FallbackProperties.DEFAULT_CONTEXT_WINDOW);
      QwenClient client = new QwenClient(props.transport(), env.getOrDefault("SMG_FALLBACK_API_KEY", ""));
      Long rss = opts.containsKey("server-pid")
          ? peakRssKb(Path.of("/proc", Long.parseLong(opts.get("server-pid")) + "", "status")) : null;
      Instant started = clock.instant();
      Report report = run(props, client, load(Path.of(opts.getOrDefault("cases", DEFAULT_CASES))), nanos, started, rss);
      Path dir = Path.of(opts.getOrDefault("out", "env-results"));
      Files.createDirectories(dir);
      Path file = dir.resolve("fallback-benchmark-" + props.model().replaceAll("[^A-Za-z0-9._-]", "_") + "-"
          + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(java.time.ZoneOffset.UTC).format(started)
          + ".json");
      Files.writeString(file, JSON.writeValueAsString(report));
      out.printf("agreement %.2f over %d cases (%d errors), p50 %d ms, p95 %d ms%nreport: %s%n", report.agreement(),
          report.cases(), report.errors(), report.latencyMs().p50(), report.latencyMs().p95(), file);
      return 0;
    } catch (IllegalArgumentException | IllegalStateException | IOException | JacksonException e) {
      out.println("benchmark failed: " + e.getMessage());
      return 1;
    }
  }

  static Report run(FallbackProperties props, QwenClient client, List<Case> cases, LongSupplier nanos, Instant started,
      Long peakRssKb) {
    List<CaseResult> results = new ArrayList<>();
    for (Case c : cases) {
      long t0 = nanos.getAsLong();
      String actual = null;
      String error = null;
      try {
        ChatResult r = client.chat(Triage.prompt(c.text()), "benchmark-" + c.id());
        actual = Triage.parse(r.content()).name();
      } catch (QwenException e) {
        error = e.getMessage();
      }
      long ms = (nanos.getAsLong() - t0) / 1_000_000;
      results.add(new CaseResult(c.id(), c.expected().name(), actual, c.expected().name().equals(actual), ms, error));
    }
    List<Long> times = results.stream().map(CaseResult::latencyMs).sorted().toList();
    long agree = results.stream().filter(CaseResult::agree).count();
    return new Report(props.model(), props.baseUrl(), started.toString(), cases.size(),
        (int) results.stream().filter(r -> r.error() != null).count(), (double) agree / cases.size(),
        new Latency(percentile(times, 50), percentile(times, 95), times.get(times.size() - 1)), peakRssKb, results);
  }

  /** Nearest-rank percentile of an ascending, non-empty list. */
  public static long percentile(List<Long> sorted, int p) {
    return sorted.get((int) Math.ceil(p / 100.0 * sorted.size()) - 1);
  }

  static List<Case> load(Path file) throws IOException {
    JsonNode root = JSON.readTree(Files.readString(file));
    if (!root.isArray() || root.isEmpty()) {
      throw new IllegalArgumentException("cases file must hold a non-empty JSON array");
    }
    return root.valueStream().map(n -> new Case(n.path("id").asString(), n.path("text").asString(),
        TriageVerdict.valueOf(n.path("expected").asString()))).toList();
  }

  /** VmHWM (peak resident set) of a Linux process from its status file, or null when not readable (Windows, macOS). */
  static Long peakRssKb(Path status) {
    try {
      return Files.readAllLines(status).stream().filter(l -> l.startsWith("VmHWM:"))
          .map(l -> Long.parseLong(l.replaceAll("\\D+", ""))).findFirst().orElse(null);
    } catch (IOException e) {
      return null;
    }
  }

  private static Map<String, String> options(String[] args) {
    Map<String, String> m = new HashMap<>();
    for (String a : args) {
      int eq = a.indexOf('=');
      if (!a.startsWith("--") || eq < 3) {
        throw new IllegalArgumentException("bad argument '" + a + "'; " + USAGE);
      }
      m.put(a.substring(2, eq), a.substring(eq + 1));
    }
    return m;
  }
}
