package com.smg.ai;

import static com.smg.ai.FallbackFixtures.verdict;
import static com.smg.ai.QwenStub.body;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** DEP-04 harness against the stub: latency percentiles, agreement, report file, usage and failures. */
class FallbackBenchmarkTest {
  static final Path CASES = Path.of("../../contracts/fallback/triage-cases.json");

  @TempDir
  Path tmp;
  QwenStub stub;
  final ByteArrayOutputStream captured = new ByteArrayOutputStream();
  final PrintStream out = new PrintStream(captured, true, StandardCharsets.UTF_8);
  final TestClock clock = new TestClock();

  @AfterEach
  void close() {
    if (stub != null) {
      stub.close();
    }
  }

  /** Returns the given millisecond marks in order, as nanoseconds. */
  static LongSupplier marks(long... ms) {
    AtomicInteger i = new AtomicInteger();
    return () -> ms[i.getAndIncrement()] * 1_000_000;
  }

  int run(Map<String, String> env, LongSupplier nanos, String... args) {
    return FallbackBenchmark.execute(args, env, out, clock, nanos);
  }

  String text() {
    return captured.toString(StandardCharsets.UTF_8);
  }

  Path threeCases() throws IOException {
    Path f = tmp.resolve("cases.json");
    Files.writeString(f, "[{\"id\":\"a\",\"text\":\"secret text A\",\"expected\":\"SKIP\"},"
        + "{\"id\":\"b\",\"text\":\"secret text B\",\"expected\":\"LOW_VALUE\"},"
        + "{\"id\":\"c\",\"text\":\"secret text C\",\"expected\":\"ANALYSE_WITH_PRIMARY\"}]");
    return f;
  }

  @Test
  void shippedCasesAre20AndBalanced() throws Exception {
    List<FallbackBenchmark.Case> cases = FallbackBenchmark.load(CASES);
    assertThat(cases).hasSize(20).extracting(FallbackBenchmark.Case::id).doesNotHaveDuplicates();
    assertThat(cases.stream().filter(c -> c.expected() == TriageVerdict.SKIP)).hasSize(7);
    assertThat(cases.stream().filter(c -> c.expected() == TriageVerdict.LOW_VALUE)).hasSize(5);
    assertThat(cases.stream().filter(c -> c.expected() == TriageVerdict.ANALYSE_WITH_PRIMARY)).hasSize(8);
  }

  @Test
  void percentilesAreNearestRank() {
    List<Long> v = LongStream.rangeClosed(1, 20).boxed().toList();
    assertThat(FallbackBenchmark.percentile(v, 50)).isEqualTo(10);
    assertThat(FallbackBenchmark.percentile(v, 95)).isEqualTo(19);
    assertThat(FallbackBenchmark.percentile(List.of(7L), 95)).isEqualTo(7);
  }

  @Test
  void reportHasLatencyAgreementErrorsAndNoCaseText() throws Exception {
    stub = QwenStub.http(verdict("SKIP"), verdict("SKIP"), body(500, "{}"));
    Path outDir = tmp.resolve("env-results");
    int code = run(Map.of("SMG_FALLBACK_API_KEY", "k-9"), marks(0, 10, 10, 40, 40, 100), "--base-url=" + stub.url(),
        "--model=Tiny CPU/Model:1", "--cases=" + threeCases(), "--out=" + outDir, "--server-pid=999999999");
    assertThat(code).isZero();
    Path file = outDir.resolve("fallback-benchmark-Tiny_CPU_Model_1-20260101T000000Z.json");
    assertThat(file).exists();
    String json = Files.readString(file);
    assertThat(json).doesNotContain("secret text");
    JsonNode r = QwenStub.JSON.readTree(json);
    assertThat(r.get("model").asString()).isEqualTo("Tiny CPU/Model:1");
    assertThat(r.get("startedAt").asString()).isEqualTo("2026-01-01T00:00:00Z");
    assertThat(r.get("cases").asInt()).isEqualTo(3);
    assertThat(r.get("errors").asInt()).isEqualTo(1);
    assertThat(r.get("agreement").asDouble()).isEqualTo(1.0 / 3);
    assertThat(r.get("latencyMs").get("p50").asLong()).isEqualTo(30);
    assertThat(r.get("latencyMs").get("p95").asLong()).isEqualTo(60);
    assertThat(r.get("latencyMs").get("max").asLong()).isEqualTo(60);
    assertThat(r.get("peakRssKb").isNull()).isTrue();
    JsonNode res = r.get("results");
    assertThat(res.get(0).get("agree").asBoolean()).isTrue();
    assertThat(res.get(1).get("actual").asString()).isEqualTo("SKIP");
    assertThat(res.get(1).get("agree").asBoolean()).isFalse();
    assertThat(res.get(2).get("error").asString()).isEqualTo("HTTP_RETRYABLE 500");
    assertThat(res.get(2).get("actual").isNull()).isTrue();
    assertThat(stub.headers.get(0).getFirst("Authorization")).isEqualTo("Bearer k-9");
    assertThat(text()).contains("agreement 0.33 over 3 cases (1 errors), p50 30 ms, p95 60 ms").contains(file.toString());
  }

  @Test
  void invalidModelAnswerCountsAsDisagreementNotAnError() throws Exception {
    stub = QwenStub.http(FallbackFixtures.chat("no idea"));
    Path outDir = tmp.resolve("o");
    assertThat(run(Map.of(), System::nanoTime, "--base-url=" + stub.url(), "--model=m", "--cases=" + CASES,
        "--out=" + outDir)).isZero();
    JsonNode r = QwenStub.JSON.readTree(Files.readString(outDir.resolve(
        "fallback-benchmark-m-20260101T000000Z.json")));
    assertThat(r.get("cases").asInt()).isEqualTo(20);
    assertThat(r.get("errors").asInt()).isEqualTo(20);
    assertThat(r.get("agreement").asDouble()).isZero();
    assertThat(stub.headers.get(0).getFirst("Authorization")).isNull();
  }

  @Test
  void peakRssIsReadFromTheStatusFile() throws Exception {
    Path status = tmp.resolve("status");
    Files.writeString(status, "Name:\tllama\nVmPeak:\t 9999 kB\nVmHWM:\t  123456 kB\nVmRSS:\t 100 kB\n");
    assertThat(FallbackBenchmark.peakRssKb(status)).isEqualTo(123456L);
    Files.writeString(status, "Name:\tllama\n");
    assertThat(FallbackBenchmark.peakRssKb(status)).isNull();
    assertThat(FallbackBenchmark.peakRssKb(tmp.resolve("missing"))).isNull();
  }

  @Test
  void ownProcessStatusGivesAPeakWhereProcExists() throws Exception {
    Path proc = Path.of("/proc", ProcessHandle.current().pid() + "", "status");
    if (Files.exists(proc)) {
      assertThat(FallbackBenchmark.peakRssKb(proc)).isPositive();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "--model=m", "--base-url=http://localhost:1"})
  void missingRequiredOptionsExitWith2AndPrintUsage(String arg) {
    String[] args = arg.isEmpty() ? new String[0] : new String[] {arg};
    assertThat(run(Map.of(), System::nanoTime, args)).isEqualTo(2);
    assertThat(text()).startsWith("usage: ");
  }

  @ParameterizedTest
  @ValueSource(strings = {"positional", "-x=1", "--flag", "--=x"})
  void malformedArgumentsFailWithExitCode1(String arg) {
    assertThat(run(Map.of(), System::nanoTime, "--base-url=http://localhost:1", "--model=m", arg)).isEqualTo(1);
    assertThat(text()).startsWith("benchmark failed: bad argument '" + arg + "'; usage: ");
  }

  @Test
  void unknownOneLetterOptionsAreIgnored() throws Exception {
    stub = QwenStub.http(verdict("SKIP"));
    assertThat(run(Map.of(), System::nanoTime, "--x=1", "--base-url=" + stub.url(), "--model=m", "--cases=" + CASES,
        "--out=" + tmp.resolve("o"))).isZero();
  }

  @Test
  void usageNeedsBothRequiredOptionsEvenWithOthers() {
    assertThat(run(Map.of(), System::nanoTime, "--base-url=http://localhost:1", "--out=x")).isEqualTo(2);
    assertThat(run(Map.of(), System::nanoTime, "--model=m", "--out=x")).isEqualTo(2);
  }

  @Test
  void failuresAreReportedWithExitCode1() throws Exception {
    stub = QwenStub.http(verdict("SKIP"));
    String base = "--base-url=" + stub.url();
    Path badJson = tmp.resolve("bad.json");
    Files.writeString(badJson, "{not json");
    Path notArray = tmp.resolve("obj.json");
    Files.writeString(notArray, "{}");
    Path empty = tmp.resolve("empty.json");
    Files.writeString(empty, "[]");
    Path aFile = tmp.resolve("afile");
    Files.writeString(aFile, "x");
    for (String[] args : List.of(
        new String[] {"--base-url=http://llm.example", "--model=m", "--cases=" + CASES},
        new String[] {base, "--model=m", "--cases=" + tmp.resolve("missing.json")},
        new String[] {base, "--model=m", "--cases=" + badJson},
        new String[] {base, "--model=m", "--cases=" + notArray},
        new String[] {base, "--model=m", "--cases=" + empty},
        new String[] {base, "--model=m", "--cases=" + CASES, "--server-pid=abc"},
        new String[] {base, "--model=m", "--cases=" + CASES, "--out=" + aFile})) {
      assertThat(run(Map.of(), System::nanoTime, args)).as(String.join(" ", args)).isEqualTo(1);
    }
    assertThat(text()).contains("benchmark failed: ");
  }

  @Test
  void mainWritesTheReportOrThrows() throws Exception {
    stub = QwenStub.http(verdict("SKIP"));
    Path outDir = tmp.resolve("main-out");
    FallbackBenchmark.main(new String[] {"--base-url=" + stub.url(), "--model=m", "--cases=" + CASES,
        "--out=" + outDir});
    try (var files = Files.list(outDir)) {
      assertThat(files).hasSize(1);
    }
    assertThatThrownBy(() -> FallbackBenchmark.main(new String[0])).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void loadRejectsEmptyAndNonArrayFiles() throws Exception {
    Path f = tmp.resolve("x.json");
    Files.writeString(f, "{\"a\":1}");
    assertThatThrownBy(() -> FallbackBenchmark.load(f)).isInstanceOf(IllegalArgumentException.class);
    Files.writeString(f, "[]");
    assertThatThrownBy(() -> FallbackBenchmark.load(f)).isInstanceOf(IllegalArgumentException.class);
  }
}
