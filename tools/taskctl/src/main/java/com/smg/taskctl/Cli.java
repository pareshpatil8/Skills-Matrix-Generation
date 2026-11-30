package com.smg.taskctl;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Command dispatcher. Any failure is an exception, reported as "error: ..." with exit code 1. */
public final class Cli {
    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{7,40}");
    private static final Pattern TASK_NUM = Pattern.compile("T(\\d+)");

    /** Replaceable so tests can observe the exit code. */
    static IntConsumer exit = System::exit;

    private final Clock clock;
    private final Git git;
    private final PrintStream out;
    private final PrintStream err;

    public Cli(Clock clock, Git git, PrintStream out, PrintStream err) {
        this.clock = clock;
        this.git = git;
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        exit.accept(new Cli(Clock.systemUTC(), new ProcGit(Path.of(".")), System.out, System.err).run(args));
    }

    public int run(String... args) {
        try {
            List<String> pos = new ArrayList<>();
            Map<String, String> opt = new LinkedHashMap<>();
            for (int i = 0; i < args.length; i++) {
                if (!args[i].startsWith("--")) {
                    pos.add(args[i]);
                } else if (i + 1 < args.length) {
                    opt.put(args[i], args[++i]);
                } else {
                    throw new IllegalArgumentException("missing value for " + args[i]);
                }
            }
            if (pos.isEmpty()) {
                throw new IllegalArgumentException("usage: taskctl [--file f] <command> [args]");
            }
            Path file = Path.of(opt.getOrDefault("--file", "docs/execution/task-graph.yaml"));
            Graph g = Graph.load(file);
            g.requireValid();
            List<String> a = pos.subList(1, pos.size());
            switch (pos.get(0)) {
                case "validate" -> out.println("OK");
                case "critical-path" -> criticalPath(g);
                case "report" -> report(g);
                case "next" -> next(g, file);
                case "claim" -> claim(g, need(a, 2), opt, file);
                case "heartbeat" -> heartbeat(g, need(a, 1), file);
                case "status" -> status(g, need(a, 2), file);
                case "complete" -> complete(g, need(a, 2), file);
                case "link" -> link(g, need(a, 2), file);
                case "add-child" -> addChild(g, need(a, 3), opt, file);
                case "recover" -> recover(g, file);
                default -> throw new IllegalArgumentException("unknown command " + pos.get(0));
            }
            return 0;
        } catch (Exception e) {
            err.println("error: " + e.getMessage());
            return 1;
        }
    }

    private static List<String> need(List<String> a, int n) {
        if (a.size() < n) {
            throw new IllegalArgumentException("missing arguments");
        }
        return a;
    }

    /** Never saves an invalid graph. */
    private static void save(Graph g, Path file) throws Exception {
        g.requireValid();
        g.save(file);
    }

    private String lease() {
        return Instant.now(clock).truncatedTo(ChronoUnit.SECONDS).plus(30, ChronoUnit.MINUTES).toString();
    }

    private void criticalPath(Graph g) {
        Graph.Plan p = g.plan();
        out.println("remaining: " + p.total());
        out.println("critical: " + String.join(" -> ", p.critical()));
        p.slack().entrySet().stream().filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<String, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> out.println("float " + e.getKey() + " " + e.getValue()));
    }

    private void next(Graph g, Path file) throws Exception {
        for (Map<String, Object> t : g.tasks()) {
            if (Graph.status(t) == Status.BLOCKED && Graph.deps(t).stream().allMatch(g::satisfied)) {
                t.put("status", (Boolean) t.get("external") ? "EXTERNAL_WAIT" : "READY");
            }
        }
        save(g, file);
        Graph.Plan p = g.plan();
        ready(g, p).forEach(id -> out.println(id + " float=" + p.slack().get(id)));
    }

    private List<String> ready(Graph g, Graph.Plan p) {
        return with(g, Status.READY).stream()
                .sorted(Comparator.comparing((String id) -> p.slack().get(id)).thenComparing(Comparator.naturalOrder()))
                .toList();
    }

    private void claim(Graph g, List<String> a, Map<String, String> opt, Path file) throws Exception {
        Map<String, Object> t = g.task(a.get(0));
        if (Graph.status(t) != Status.READY) {
            throw new IllegalArgumentException(a.get(0) + " is not READY");
        }
        if (!SHA.matcher(opt.getOrDefault("--base", "")).matches()) {
            throw new IllegalArgumentException("claim requires --base <sha>");
        }
        t.put("status", "RUNNING");
        t.put("owner", a.get(1));
        t.put("branch", opt.get("--branch"));
        t.put("base_commit", opt.get("--base"));
        t.put("lease_expires_at", lease());
        save(g, file);
    }

    private void heartbeat(Graph g, List<String> a, Path file) throws Exception {
        Map<String, Object> t = g.task(a.get(0));
        if (!Graph.status(t).leased()) {
            throw new IllegalArgumentException(a.get(0) + " holds no lease");
        }
        t.put("lease_expires_at", lease());
        save(g, file);
    }

    private void status(Graph g, List<String> a, Path file) throws Exception {
        Map<String, Object> t = g.task(a.get(0));
        Status s = Status.valueOf(a.get(1));
        if (s == Status.DONE) {
            throw new IllegalArgumentException("use complete to mark DONE");
        }
        if (s == Status.READY && !Graph.deps(t).stream().allMatch(g::satisfied)) {
            throw new IllegalArgumentException(a.get(0) + " has unmet dependencies");
        }
        if (s.leased()) {
            if (t.get("owner") == null) {
                throw new IllegalArgumentException(a.get(0) + " has no owner; use claim");
            }
            t.put("lease_expires_at", lease());
        }
        t.put("status", s.name());
        save(g, file);
    }

    private void link(Graph g, List<String> a, Path file) throws Exception {
        List<String> deps = Graph.deps(g.task(a.get(0)));
        if (deps.contains(a.get(1))) {
            throw new IllegalArgumentException(a.get(0) + " already depends on " + a.get(1));
        }
        deps.add(a.get(1));
        save(g, file);
    }

    private void complete(Graph g, List<String> a, Path file) throws Exception {
        Map<String, Object> t = g.task(a.get(0));
        String sha = a.get(1);
        Path reports = file.resolveSibling("reports");
        Path gate = reports.resolve(a.get(0) + "-gate.txt");
        if (!SHA.matcher(sha).matches()) {
            throw new IllegalArgumentException("not a commit sha: " + sha);
        }
        if (!Set.of(Status.RUNNING, Status.TESTING, Status.REVIEW, Status.FIXING).contains(Graph.status(t))) {
            throw new IllegalArgumentException(a.get(0) + " is " + t.get("status") + ", not in progress");
        }
        if (!Graph.deps(t).stream().allMatch(g::satisfied)) {
            throw new IllegalArgumentException(a.get(0) + " has unmet dependencies");
        }
        List<String> gateLines = Files.isRegularFile(gate) ? Files.readAllLines(gate) : List.of();
        if (gateLines.isEmpty() || !gateLines.get(0).equals("GATE PASS " + sha)) {
            throw new IllegalArgumentException(gate + " must start with 'GATE PASS " + sha + "'");
        }
        Path log = reports.resolve(a.get(0) + "-gate.log");
        if (!Files.isRegularFile(log) || !Files.readString(log).contains("BUILD SUCCESS")) {
            throw new IllegalArgumentException(log + " must contain 'BUILD SUCCESS'");
        }
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(log)));
        if (gateLines.size() < 2 || !gateLines.get(1).equals("LOG-SHA256 " + digest)) {
            throw new IllegalArgumentException(gate + " line 2 must be 'LOG-SHA256 " + digest + "'");
        }
        if (!git.commitExists(sha)) {
            throw new IllegalArgumentException("commit not found: " + sha);
        }
        if (!git.isAncestor(sha, "HEAD")) {
            throw new IllegalArgumentException(sha + " is not on HEAD");
        }
        String base = java.util.Objects.toString(t.get("base_commit"), null); // an all-digit sha parses as a YAML int
        if (base == null || !SHA.matcher(base).matches() || !git.isAncestor(base, sha) || git.isAncestor(sha, base)) {
            throw new IllegalArgumentException("base_commit " + base + " is not a strict ancestor of " + sha);
        }
        t.put("status", "DONE");
        t.put("head_commit", sha);
        t.put("lease_expires_at", null);
        save(g, file);
    }

    private void addChild(Graph g, List<String> a, Map<String, String> opt, Path file) throws Exception {
        int n = g.tasks().stream().map(t -> TASK_NUM.matcher((String) t.get("id"))).filter(Matcher::matches)
                .mapToInt(m -> Integer.parseInt(m.group(1))).max().orElse(0) + 1;
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", String.format("T%02d", n));
        t.put("parent", a.get(0));
        t.put("title", a.get(1));
        t.put("depends_on", opt.containsKey("--deps") ? Arrays.asList(opt.get("--deps").split(",")) : List.of());
        t.put("effort", Integer.parseInt(a.get(2)));
        t.put("status", "BLOCKED");
        t.put("external", false);
        for (String k : List.of("owner", "branch", "base_commit", "head_commit", "lease_expires_at")) {
            t.put(k, null);
        }
        t.put("retry_count", 0);
        g.tasks().add(t);
        save(g, file);
        out.println(t.get("id"));
    }

    private void recover(Graph g, Path file) throws Exception {
        Instant now = Instant.now(clock);
        for (Map<String, Object> t : g.tasks()) {
            Object lease = t.get("lease_expires_at");
            if (Graph.status(t).leased() && (lease == null || !Instant.parse((String) lease).isAfter(now))) {
                t.put("status", "RECOVERING");
                t.put("retry_count", (Integer) t.get("retry_count") + 1);
                out.println(t.get("id"));
            }
        }
        save(g, file);
    }

    private void report(Graph g) {
        Graph.Plan p = g.plan();
        Map<Status, Integer> counts = new EnumMap<>(Status.class);
        g.tasks().forEach(t -> counts.merge(Graph.status(t), 1, Integer::sum));
        out.println("tasks: " + counts.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(" ")));
        out.println("critical path: " + p.total() + " points: " + String.join(" -> ", p.critical()));
        out.println("READY: " + String.join(" ", ready(g, p)));
        out.println("EXTERNAL_WAIT: " + String.join(" ", with(g, Status.EXTERNAL_WAIT)));
        out.println("RECOVERING: " + String.join(" ", with(g, Status.RECOVERING)));
        out.println("FAILED: " + String.join(" ", with(g, Status.FAILED)));
    }

    private List<String> with(Graph g, Status s) {
        return g.tasks().stream().filter(t -> Graph.status(t) == s).map(t -> (String) t.get("id")).toList();
    }
}
