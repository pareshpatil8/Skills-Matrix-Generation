package com.smg.ingest.gitlab;

import com.smg.audit.AuditService;
import com.smg.audit.AuditService.Category;
import com.smg.audit.AuditService.Outcome;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Temporary partial git retrieval of a diff GitLab truncated (CR-04, PR-F053, PR-F062, DRD §38.1). Each call works in
 * its own directory under the cache root and deletes it in {@code finally}; a startup sweep removes orphans of a
 * crash. No source persists outside the stored diff. git runs without a shell and with a clean environment: the
 * token travels only as an {@code http.extraHeader} in that environment (never argv, URL or log), redirects are off
 * and only the allowed transport protocols may be used.
 */
@Component
class GitDiffFetcher {
  static final String PREFIX = "gitfetch-";
  private static final long POLL_MILLIS = 50;
  static final String CAP_EXCEEDED = "fetched data exceeds the size cap";
  private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

  private final Path root;
  private final Duration timeout;
  private final long maxBytes;
  private final int depth;
  private final String protocols;
  private final Duration orphanAge;
  private final AuditService audit;
  private final Clock clock;

  @Autowired
  GitDiffFetcher(AuditService audit, @Value("${smg.git-fetch.cache-root:${java.io.tmpdir}/smg-git-fetch}") Path root,
      @Value("${smg.git-fetch.timeout:PT2M}") Duration timeout,
      @Value("${smg.git-fetch.max-bytes:268435456}") long maxBytes, @Value("${smg.git-fetch.depth:1}") int depth,
      @Value("${smg.git-fetch.orphan-age:PT1H}") Duration orphanAge,
      @Value("${smg.sources.allow-plaintext-http:false}") boolean plaintext) {
    this(audit, root, timeout, maxBytes, depth, orphanAge, plaintext ? "https:http" : "https", Clock.systemUTC());
  }

  GitDiffFetcher(AuditService audit, Path root, Duration timeout, long maxBytes, int depth, Duration orphanAge,
      String protocols, Clock clock) {
    if (!timeout.isPositive() || maxBytes < 1 || depth < 1 || orphanAge.isNegative()) {
      throw new IllegalArgumentException("smg.git-fetch: timeout, max-bytes and depth must be positive");
    }
    this.audit = audit;
    this.root = root;
    this.timeout = timeout;
    this.maxBytes = maxBytes;
    this.depth = depth;
    this.protocols = protocols;
    this.orphanAge = orphanAge;
    this.clock = clock;
  }

  /** The unified diff {@code base..head} of one merge request, fetched partially and shallowly into a temp dir. */
  String diff(String remote, String token, String base, String head) {
    if (!SHA.matcher(base).matches() || !SHA.matcher(head).matches()) {
      throw new GitFetchException("invalid commit id", false);
    }
    Path dir = null;
    try {
      Files.createDirectories(root);
      dir = Files.createTempDirectory(root, PREFIX);
      run(dir, token, "init", "-q");
      run(dir, token, "remote", "add", "--", "origin", remote);
      run(dir, token, "fetch", "-q", "--depth=" + depth, "--filter=blob:none", "origin", base, head);
      run(dir, token, "diff", "--no-color", "--no-ext-diff", "--no-textconv", base, head);
      checkSize(dir);
      return new String(Files.readAllBytes(dir.resolve(OUT)), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new GitFetchException("git workspace error", true);
    } finally {
      if (dir != null) {
        cleanup(dir);
      }
    }
  }

  private static final String OUT = "git.out";

  /** Environment and argument list of one git call; the token appears in the environment only. */
  ProcessBuilder builder(Path dir, String token, List<String> args) {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(args);
    ProcessBuilder pb = new ProcessBuilder(command).directory(dir.toFile())
        .redirectOutput(dir.resolve(OUT).toFile()).redirectError(ProcessBuilder.Redirect.DISCARD); // stderr is never diff text
    Map<String, String> env = pb.environment();
    env.clear();
    for (String keep : List.of("PATH", "SystemRoot")) {
      String value = System.getenv(keep);
      if (value != null) {
        env.put(keep, value);
      }
    }
    for (String home : List.of("HOME", "USERPROFILE", "XDG_CONFIG_HOME")) {
      env.put(home, dir.toString()); // no user or credential-helper config is read
    }
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_TERMINAL_PROMPT", "0");
    env.put("GIT_ALLOW_PROTOCOL", protocols);
    env.put("GIT_CONFIG_COUNT", "3");
    env.put("GIT_CONFIG_KEY_0", "http.extraHeader");
    env.put("GIT_CONFIG_VALUE_0", "Authorization: Basic "
        + Base64.getEncoder().encodeToString(("oauth2:" + token).getBytes(StandardCharsets.UTF_8)));
    env.put("GIT_CONFIG_KEY_1", "http.followRedirects");
    env.put("GIT_CONFIG_VALUE_1", "false");
    env.put("GIT_CONFIG_KEY_2", "core.quotePath");
    env.put("GIT_CONFIG_VALUE_2", "false"); // non-ASCII paths stay readable in the diff headers
    return pb;
  }

  /** Runs one git call; while it runs the directory is watched, and git is killed as soon as it exceeds the cap. */
  private void run(Path dir, String token, String... args) throws IOException {
    Process process = builder(dir, token, List.of(args)).start();
    try {
      long deadline = System.nanoTime() + timeout.toNanos();
      while (!process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
        if (size(dir.toFile()) > maxBytes) {
          stop(process);
          throw new GitFetchException(CAP_EXCEEDED, false);
        }
        if (System.nanoTime() - deadline >= 0) {
          stop(process);
          throw new GitFetchException("git " + args[0] + " timed out", true);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      stop(process);
      throw new GitFetchException("git " + args[0] + " interrupted", true);
    }
    if (process.exitValue() != 0) {
      throw new GitFetchException("git " + args[0] + " failed (exit " + process.exitValue() + ")", false);
    }
  }

  private static void stop(Process process) {
    process.descendants().forEach(ProcessHandle::destroyForcibly); // git-remote-https is a child
    process.destroyForcibly();
    process.onExit().join(); // reaped before the directory is deleted
  }

  /** Fetched objects and diff text together stay under the cap. */
  private void checkSize(Path dir) {
    if (size(dir.toFile()) > maxBytes) {
      throw new GitFetchException(CAP_EXCEEDED, false);
    }
  }

  /** Bytes of all files below {@code f}; tolerant of files git deletes while we count. */
  static long size(File f) {
    File[] children = f.listFiles();
    return children == null ? f.length() : Stream.of(children).mapToLong(GitDiffFetcher::size).sum();
  }

  /** Best-effort delete (DRD §38.1), always audited; never throws. */
  void cleanup(Path dir) {
    String reason = null;
    try {
      delete(dir);
    } catch (IOException e) {
      reason = "temporary git directory not fully deleted";
    }
    audit.record(Category.JOB_CONTROL, "GIT_TEMP_CLEANUP", reason == null ? Outcome.SUCCESS : Outcome.FAILURE, null,
        "TEMP_DIR", dir.getFileName().toString(), reason);
  }

  void delete(Path dir) throws IOException {
    List<Path> all;
    try (Stream<Path> files = Files.walk(dir)) {
      all = files.sorted(Comparator.reverseOrder()).toList();
    }
    for (Path p : all) {
      p.toFile().setWritable(true); // git marks pack files read-only; Windows refuses to delete those
      Files.delete(p);
    }
  }

  /** Startup: removes directories a crashed task left behind. */
  @EventListener(ApplicationReadyEvent.class)
  void sweep() {
    File[] children = root.toFile().listFiles();
    if (children == null) {
      return;
    }
    long cutoff = Instant.now(clock).minus(orphanAge).toEpochMilli();
    for (File child : children) {
      if (child.getName().startsWith(PREFIX) && child.lastModified() <= cutoff) {
        cleanup(child.toPath());
      }
    }
  }
}
