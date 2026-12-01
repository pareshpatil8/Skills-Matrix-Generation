package com.smg.ingest.gitlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.smg.audit.AuditService;
import com.smg.audit.AuditService.Category;
import com.smg.audit.AuditService.Outcome;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class GitDiffFetcherTest {
  static final String TOKEN = "glpat-SECRET-token";
  static final String AUTH = "Basic " + Base64.getEncoder().encodeToString(("oauth2:" + TOKEN).getBytes(StandardCharsets.UTF_8));
  static final String SHA = "a".repeat(40);

  @TempDir
  Path tmp;

  final AuditService audit = mock(AuditService.class);

  GitDiffFetcher fetcher(Path root, Duration timeout, long maxBytes, String protocols) {
    return new GitDiffFetcher(audit, root, timeout, maxBytes, 2, Duration.ofHours(1), protocols, Clock.systemUTC());
  }

  Path root() {
    return tmp.resolve("cache");
  }

  String remote(GitRepo repo) {
    return repo.baseUrl() + "/g/p4.git";
  }

  long leftovers() throws IOException {
    try (var s = Files.list(root())) {
      return s.count();
    }
  }

  void cleaned(Outcome outcome, int times) {
    verify(audit, org.mockito.Mockito.times(times)).record(eq(Category.JOB_CONTROL), eq("GIT_TEMP_CLEANUP"), eq(outcome),
        isNull(), eq("TEMP_DIR"), anyString(), outcome == Outcome.SUCCESS ? isNull() : anyString());
  }

  @Test
  void fetchesTheDiffAndDeletesTheTemporaryDirectory() throws IOException {
    GitRepo repo = new GitRepo(tmp.resolve("r"), "two");
    String diff = fetcher(root(), Duration.ofSeconds(30), 10_000_000, "file").diff(remote(repo), TOKEN, repo.base, repo.head);
    assertThat(diff).contains("diff --git a/a.txt b/a.txt", "+two");
    assertThat(leftovers()).isZero();
    cleaned(Outcome.SUCCESS, 1);
  }

  @Test
  void rejectsMalformedCommitIdsBeforeTouchingDisk() {
    GitDiffFetcher f = fetcher(root(), Duration.ofSeconds(30), 1000, "file");
    for (String[] ids : new String[][] {{"--upload-pack=x", SHA}, {SHA, "abc"}, {SHA, SHA + "0"}}) {
      assertThatThrownBy(() -> f.diff("file:///x", TOKEN, ids[0], ids[1])).isInstanceOf(GitFetchException.class)
          .hasMessage("invalid commit id").satisfies(e -> assertThat(((GitFetchException) e).retryable).isFalse());
    }
    assertThat(root()).doesNotExist();
    verify(audit, never()).record(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void sha256ObjectIdsAreAccepted() {
    assertThatThrownBy(() -> fetcher(root(), Duration.ofSeconds(30), 10_000_000, "file")
        .diff("file:///missing.git", TOKEN, "b".repeat(64), "c".repeat(64)))
        .hasMessage("git fetch failed (exit 128)");
  }

  @Test
  void gitFailureHasAFixedReasonAndStillCleansUp() throws IOException {
    GitRepo repo = new GitRepo(tmp.resolve("r"), "two");
    assertThatThrownBy(() -> fetcher(root(), Duration.ofSeconds(30), 10_000_000, "file")
        .diff(remote(repo), TOKEN, repo.base, "d".repeat(40)))
        .isInstanceOf(GitFetchException.class).hasMessage("git fetch failed (exit 128)")
        .satisfies(e -> assertThat(((GitFetchException) e).retryable).isFalse());
    assertThat(leftovers()).isZero();
    cleaned(Outcome.SUCCESS, 1);
  }

  @Test
  void aProtocolOutsideTheAllowListIsRefused() throws IOException {
    GitRepo repo = new GitRepo(tmp.resolve("r"), "two");
    assertThatThrownBy(() -> fetcher(root(), Duration.ofSeconds(30), 10_000_000, "https")
        .diff(remote(repo), TOKEN, repo.base, repo.head)).hasMessage("git fetch failed (exit 128)");
    assertThat(leftovers()).isZero();
  }

  @Test
  void aHungServerTimesOutRetryableAndEveryGitProcessIsKilled() throws Exception {
    hang(Duration.ofSeconds(5), false, "git fetch timed out");
  }

  @Test
  void interruptionIsRetryableKeepsTheFlagAndEveryGitProcessIsKilled() throws Exception {
    hang(Duration.ofSeconds(60), true, "git fetch interrupted");
  }

  /** git fetch against a server that never answers; waits for git and its transport child, then times out or is interrupted. */
  private void hang(Duration timeout, boolean interrupt, String message) throws Exception {
    try (ServerSocket silent = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
      String remote = "http://127.0.0.1:" + silent.getLocalPort() + "/g/p4.git";
      java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
      java.util.concurrent.atomic.AtomicBoolean flag = new java.util.concurrent.atomic.AtomicBoolean();
      Thread worker = new Thread(() -> {
        try {
          fetcher(root(), timeout, 10_000_000, "http").diff(remote, TOKEN, SHA, SHA);
        } catch (RuntimeException e) {
          error.set(e);
          flag.set(Thread.currentThread().isInterrupted());
        }
      });
      worker.start();
      List<ProcessHandle> procs = List.of();
      for (long end = System.nanoTime() + Duration.ofSeconds(10).toNanos(); procs.size() < 2 && System.nanoTime() < end;) {
        Thread.sleep(20);
        procs = ProcessHandle.current().descendants().toList();
      }
      assertThat(procs).hasSizeGreaterThanOrEqualTo(2);
      List<ProcessHandle> direct = ProcessHandle.current().children().toList(); // git itself, captured while alive
      if (interrupt) {
        worker.interrupt();
      }
      worker.join(30_000);
      assertThat(error.get()).isInstanceOf(GitFetchException.class).hasMessage(message);
      assertThat(((GitFetchException) error.get()).retryable).isTrue();
      assertThat(flag.get()).isEqualTo(interrupt);
      // stop() reaps the direct git child before the exception leaves run(); without it git would still be blocked
      // reading the silent socket here (it only dies later, once its working directory is gone).
      assertThat(direct).isNotEmpty().noneMatch(ProcessHandle::isAlive);
      for (long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
          procs.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < end;) {
        Thread.sleep(50);
      }
      assertThat(procs).noneMatch(ProcessHandle::isAlive);
    }
    assertThat(leftovers()).isZero();
    cleaned(Outcome.SUCCESS, 1);
  }

  @Test
  void theSizeCapCoversTheDiff() throws IOException {
    GitRepo repo = new GitRepo(tmp.resolve("r"), "two");
    assertThatThrownBy(() -> fetcher(root(), Duration.ofSeconds(30), 10, "file").diff(remote(repo), TOKEN, repo.base,
        repo.head)).hasMessage("fetched data exceeds the size cap");
    assertThat(leftovers()).isZero();
    // the exact boundary: a cap equal to the size passes
    GitRepo second = new GitRepo(tmp.resolve("s"), "two");
    long size = capFor(second);
    assertThat(fetcher(root(), Duration.ofSeconds(30), size, "file").diff(remote(second), TOKEN, second.base, second.head))
        .contains("+two");
    assertThatThrownBy(() -> fetcher(root(), Duration.ofSeconds(30), size - 1, "file").diff(remote(second), TOKEN,
        second.base, second.head)).hasMessage("fetched data exceeds the size cap");
  }

  /**
   * Portable stand-in for a shell one-liner (tests also run on Windows): the current JVM in single-file source mode
   * runs {@code body} with the arguments in {@code a}. The source lives outside the git workspace so it adds no size.
   */
  List<String> java(String name, String body) {
    Path src = tmp.resolve(name + ".java");
    try {
      Files.writeString(src, "class " + name + " { public static void main(String[] a) throws Exception { " + body + " } }");
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    String jvm = ProcessHandle.current().info().command().orElseThrow();
    return new java.util.ArrayList<>(List.of(jvm, src.toString()));
  }

  /** A fetcher whose {@code fetch} is a shell script run in the workspace; the other git calls are real. */
  GitDiffFetcher scripted(Duration timeout, long maxBytes, java.util.function.ToLongFunction<Long> script) {
    return new GitDiffFetcher(audit, root(), timeout, maxBytes, 2, Duration.ofHours(1), "file", Clock.systemUTC()) {
      @Override
      ProcessBuilder builder(Path dir, String token, List<String> args) {
        ProcessBuilder pb = super.builder(dir, token, args);
        if (args.get(0).equals("fetch")) {
          long bytes = script.applyAsLong(GitDiffFetcher.size(dir.toFile()));
          List<String> cmd = java("FillAndHang", "java.nio.file.Files.write(java.nio.file.Path.of(\"big\"),"
              + " new byte[Integer.parseInt(a[0])]); Thread.sleep(30_000);");
          cmd.add(String.valueOf(bytes));
          pb.command(cmd);
        }
        return pb;
      }
    };
  }

  @Test
  void gitIsKilledAsSoonAsTheFetchGrowsPastTheCap() throws IOException {
    long start = System.nanoTime();
    assertThatThrownBy(() -> scripted(Duration.ofSeconds(60), 200_000, used -> 200_000 - used + 1)
        .diff("file:///x", TOKEN, SHA, SHA)).isInstanceOf(GitFetchException.class)
        .hasMessage("fetched data exceeds the size cap")
        .satisfies(e -> assertThat(((GitFetchException) e).retryable).isFalse());
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    assertThat(ProcessHandle.current().descendants().filter(h -> h.info().commandLine().orElse("").contains("FillAndHang")))
        .isEmpty();
    assertThat(leftovers()).isZero();
  }

  @Test
  void aFetchExactlyAtTheCapIsNotStopped() {
    assertThatThrownBy(() -> scripted(Duration.ofSeconds(2), 200_000, used -> 200_000 - used)
        .diff("file:///x", TOKEN, SHA, SHA)).hasMessage("git fetch timed out");
  }

  @Test
  void stderrIsNeverPartOfTheDiff() throws IOException {
    GitRepo repo = new GitRepo(tmp.resolve("e"), "two");
    GitDiffFetcher noisy = new GitDiffFetcher(audit, root(), Duration.ofSeconds(30), 10_000_000, 2, Duration.ofHours(1),
        "file", Clock.systemUTC()) {
      @Override
      ProcessBuilder builder(Path dir, String token, List<String> args) {
        ProcessBuilder pb = super.builder(dir, token, args);
        if (args.get(0).equals("diff")) {
          pb.command(java("Noisy", "System.err.println(\"warning: bad\"); System.out.print(\"the-diff\\n\");"));
        }
        return pb;
      }
    };
    assertThat(noisy.diff(remote(repo), TOKEN, repo.base, repo.head)).isEqualTo("the-diff\n");
  }

  /** Size of the directory after a successful run, measured by a fetcher that keeps it (delete overridden). */
  long capFor(GitRepo repo) throws IOException {
    Path keep = tmp.resolve("keep");
    GitDiffFetcher probe = new GitDiffFetcher(audit, keep, Duration.ofSeconds(30), Long.MAX_VALUE, 2, Duration.ofHours(1),
        "file", Clock.systemUTC()) {
      @Override
      void delete(Path dir) {
        // keep the directory to measure it
      }
    };
    probe.diff(remote(repo), TOKEN, repo.base, repo.head);
    try (var dirs = Files.list(keep)) {
      return GitDiffFetcher.size(dirs.findFirst().orElseThrow().toFile());
    }
  }

  @Test
  void anUnusableCacheRootIsARetryableWorkspaceError() throws IOException {
    Path file = Files.writeString(tmp.resolve("file"), "x");
    assertThatThrownBy(() -> fetcher(file, Duration.ofSeconds(30), 1000, "file").diff("file:///x", TOKEN, SHA, SHA))
        .hasMessage("git workspace error").satisfies(e -> assertThat(((GitFetchException) e).retryable).isTrue());
    verify(audit, never()).record(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void theTokenIsInTheEnvironmentOnlyAndGitIsLockedDown() {
    ProcessBuilder pb = fetcher(root(), Duration.ofSeconds(30), 1000, "https").builder(tmp, TOKEN,
        List.of("fetch", "origin"));
    assertThat(pb.command()).containsExactly("git", "fetch", "origin");
    assertThat(String.join(" ", pb.command())).doesNotContain(TOKEN).doesNotContain(AUTH);
    assertThat(pb.directory()).isEqualTo(tmp.toFile());
    assertThat(pb.redirectErrorStream()).isFalse();
    assertThat(pb.redirectError()).isEqualTo(ProcessBuilder.Redirect.DISCARD);
    Map<String, String> env = pb.environment();
    assertThat(env).containsEntry("GIT_CONFIG_KEY_0", "http.extraHeader")
        .containsEntry("GIT_CONFIG_VALUE_0", "Authorization: " + AUTH)
        .containsEntry("GIT_CONFIG_KEY_1", "http.followRedirects").containsEntry("GIT_CONFIG_VALUE_1", "false")
        .containsEntry("GIT_CONFIG_COUNT", "3").containsEntry("GIT_CONFIG_KEY_2", "core.quotePath")
        .containsEntry("GIT_CONFIG_VALUE_2", "false").containsEntry("GIT_ALLOW_PROTOCOL", "https")
        .containsEntry("GIT_CONFIG_NOSYSTEM", "1").containsEntry("GIT_TERMINAL_PROMPT", "0")
        .containsEntry("HOME", tmp.toString()).containsEntry("USERPROFILE", tmp.toString())
        .containsEntry("XDG_CONFIG_HOME", tmp.toString()).containsEntry("PATH", System.getenv("PATH"));
    assertThat(env.keySet()).allMatch(k -> k.startsWith("GIT_") || List.of("PATH", "SystemRoot", "HOME", "USERPROFILE",
        "XDG_CONFIG_HOME").contains(k));
  }

  @Test
  void gitSendsTheTokenAsAHeaderNeverFollowsRedirectsAndNothingIsLogged() throws IOException {
    List<String> auth = new CopyOnWriteArrayList<>();
    List<String> elsewhere = new CopyOnWriteArrayList<>();
    HttpServer other = server(ex -> elsewhere.add(ex.getRequestURI().toString()), null);
    HttpServer first = server(ex -> auth.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization"))),
        "http://127.0.0.1:" + other.getAddress().getPort() + "/g/p4.git/info/refs");
    ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(
        org.slf4j.Logger.ROOT_LOGGER_NAME);
    var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    root.addAppender(appender);
    try {
      String remote = "http://127.0.0.1:" + first.getAddress().getPort() + "/g/p4.git";
      assertThatThrownBy(() -> fetcher(root(), Duration.ofSeconds(30), 10_000_000, "http").diff(remote, TOKEN, SHA, SHA))
          .hasMessage("git fetch failed (exit 128)");
      assertThat(auth).isNotEmpty().containsOnly(AUTH);
      assertThat(elsewhere).isEmpty();
      assertThat(appender.list.toString()).doesNotContain(TOKEN).doesNotContain(AUTH);
      verify(audit).record(eq(Category.JOB_CONTROL), eq("GIT_TEMP_CLEANUP"), eq(Outcome.SUCCESS), isNull(),
          eq("TEMP_DIR"), anyString(), isNull());
    } finally {
      root.detachAppender(appender);
      first.stop(0);
      other.stop(0);
    }
  }

  private static HttpServer server(java.util.function.Consumer<com.sun.net.httpserver.HttpExchange> seen, String redirect)
      throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", ex -> {
      seen.accept(ex);
      if (redirect != null) {
        ex.getResponseHeaders().add("Location", redirect);
        ex.sendResponseHeaders(302, -1);
      } else {
        ex.sendResponseHeaders(404, -1);
      }
      ex.close();
    });
    server.start();
    return server;
  }

  @Test
  void aFailedDeleteIsAuditedAndNeverThrown() {
    GitDiffFetcher failing = new GitDiffFetcher(audit, root(), Duration.ofSeconds(30), 10_000_000, 1, Duration.ofHours(1),
        "file", Clock.systemUTC()) {
      @Override
      void delete(Path dir) throws IOException {
        throw new IOException("locked");
      }
    };
    failing.cleanup(tmp.resolve("gitfetch-x"));
    verify(audit).record(Category.JOB_CONTROL, "GIT_TEMP_CLEANUP", Outcome.FAILURE, null, "TEMP_DIR", "gitfetch-x",
        "temporary git directory not fully deleted");
  }

  @Test
  void theStartupSweepRemovesOnlyOldOrphans() throws IOException {
    Instant now = Instant.parse("2026-06-01T12:00:00Z");
    Instant cutoff = now.minus(Duration.ofHours(1));
    Path root = Files.createDirectories(root());
    Path old = orphan(root, "gitfetch-old", cutoff.minusSeconds(60));
    Path exact = orphan(root, "gitfetch-exact", cutoff);
    Path fresh = orphan(root, "gitfetch-fresh", cutoff.plusSeconds(1));
    Path other = orphan(root, "unrelated", cutoff.minusSeconds(60));
    new GitDiffFetcher(audit, root, Duration.ofSeconds(30), 1000, 1, Duration.ofHours(1), "file",
        Clock.fixed(now, ZoneOffset.UTC)).sweep();
    assertThat(old).doesNotExist();
    assertThat(exact).doesNotExist();
    assertThat(fresh).exists();
    assertThat(other).exists();
    cleaned(Outcome.SUCCESS, 2);
  }

  @Test
  void theSweepOfAMissingRootDoesNothing() {
    fetcher(root(), Duration.ofSeconds(30), 1000, "file").sweep();
    verify(audit, never()).record(any(), any(), any(), any(), any(), any(), any());
  }

  private static Path orphan(Path root, String name, Instant modified) throws IOException {
    Path dir = Files.createDirectories(root.resolve(name).resolve("sub"));
    Files.writeString(dir.resolve("f"), "x");
    dir.getParent().toFile().setLastModified(modified.toEpochMilli());
    return dir.getParent();
  }

  @Test
  void configurationIsValidated() {
    Duration ok = Duration.ofSeconds(1);
    Clock c = Clock.systemUTC();
    assertThat(new GitDiffFetcher(audit, tmp, ok, 1, 1, Duration.ZERO, "https", c)).isNotNull();
    assertThatThrownBy(() -> new GitDiffFetcher(audit, tmp, Duration.ZERO, 1, 1, ok, "https", c))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new GitDiffFetcher(audit, tmp, ok, 0, 1, ok, "https", c))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new GitDiffFetcher(audit, tmp, ok, 1, 0, ok, "https", c))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new GitDiffFetcher(audit, tmp, ok, 1, 1, Duration.ofSeconds(-1), "https", c))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void productionConstructorMapsThePlaintextFlagToProtocols() {
    assertThat(new GitDiffFetcher(audit, tmp, Duration.ofSeconds(1), 1, 1, Duration.ofHours(1), false)
        .builder(tmp, TOKEN, List.of("init")).environment()).containsEntry("GIT_ALLOW_PROTOCOL", "https");
    assertThat(new GitDiffFetcher(audit, tmp, Duration.ofSeconds(1), 1, 1, Duration.ofHours(1), true)
        .builder(tmp, TOKEN, List.of("init")).environment()).containsEntry("GIT_ALLOW_PROTOCOL", "https:http");
  }
}
