package com.smg.ingest.gitlab;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** A local bare repository {@code <parent>/g/p4.git} with two commits, served by the file protocol in tests only. */
final class GitRepo {
  final String base;
  final String head;
  final Path parent;

  GitRepo(Path parent, String added) {
    this.parent = parent;
    try {
      Path work = Files.createDirectories(parent.resolve("work"));
      git(work, "init", "-q", "-b", "main");
      Files.writeString(work.resolve("a.txt"), "one\n");
      git(work, "add", "a.txt");
      git(work, "commit", "-q", "-m", "base");
      base = git(work, "rev-parse", "HEAD").trim();
      Files.writeString(work.resolve("a.txt"), "one\n" + added + "\n");
      git(work, "commit", "-q", "-am", "head");
      head = git(work, "rev-parse", "HEAD").trim();
      Path bare = Files.createDirectories(parent.resolve("g")).resolve("p4.git");
      git(parent, "clone", "-q", "--bare", work.toString(), bare.toString());
      git(bare, "config", "uploadpack.allowFilter", "true");
      git(bare, "config", "uploadpack.allowAnySHA1InWant", "true");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Base URL such that {@code GitLabClient.remote("g/p4")} is this repository. */
  String baseUrl() {
    return "file://" + parent;
  }

  static String git(Path dir, String... args) {
    List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.test"));
    command.addAll(List.of(args));
    try {
      Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
      String out = new String(p.getInputStream().readAllBytes());
      if (p.waitFor() != 0) {
        throw new IllegalStateException(String.join(" ", command) + ": " + out);
      }
      return out;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }
}
