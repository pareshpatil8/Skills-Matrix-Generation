package com.smg.taskctl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliTest {
    static final String HEAD = """
            version: 1
            phases:
              - {id: P0, title: Zero}
            gates:
              - {id: GO, title: open, status: OPEN}
              - {id: GR, title: resolved, status: RESOLVED}
            tasks:
            """;
    static final String SHA = "abc1234";
    static final String BASE = "1111111";

    @TempDir
    Path dir;
    Path file;
    Set<String> commits = new HashSet<>();
    Set<String> ancestry = new HashSet<>(); // "a>b" means a is an ancestor of b
    Git git = new Git() {
        @Override
        public boolean commitExists(String sha) {
            return commits.contains(sha);
        }

        @Override
        public boolean isAncestor(String a, String b) {
            return ancestry.contains(a + ">" + b);
        }
    };
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    Cli cli;

    @BeforeEach
    void setUp() {
        file = dir.resolve("g.yaml");
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00.123456Z"), ZoneOffset.UTC);
        cli = new Cli(clock, git, new PrintStream(out), new PrintStream(err));
    }

    static String task(String id, String deps, int effort, String status) {
        return lease(id, deps, effort, status, "null", 0, false);
    }

    static String lease(String id, String deps, int effort, String status, String lease, int retries, boolean external) {
        return """
                  - id: %s
                    parent: P0
                    title: t-%s
                    depends_on: [%s]
                    effort: %d
                    status: %s
                    external: %b
                    owner: null
                    branch: null
                    base_commit: 1111111
                    head_commit: null
                    lease_expires_at: %s
                    retry_count: %d
                """.formatted(id, id, deps, effort, status, external, lease, retries);
    }

    /** Diamond A -> (B, C) -> D plus external X after A. Critical: A B D = 7. */
    static String diamond() {
        return task("A", "GR", 2, "READY") + task("B", "A", 3, "BLOCKED") + task("C", "A", 1, "BLOCKED")
                + task("D", "B, C, GR", 2, "BLOCKED") + lease("X", "A", 0, "BLOCKED", "null", 0, true);
    }

    int run(String tasks, String... args) throws Exception {
        Files.writeString(file, HEAD + tasks);
        return go(args);
    }

    int go(String... args) {
        out.reset();
        err.reset();
        String[] full = new String[args.length + 2];
        full[0] = "--file";
        full[1] = file.toString();
        System.arraycopy(args, 0, full, 2, args.length);
        return cli.run(full);
    }

    String stdout() {
        return out.toString();
    }

    String stderr() {
        return err.toString();
    }

    String saved() throws Exception {
        return Files.readString(file);
    }

    void bad(String tasks, String message) throws Exception {
        assertEquals(1, run(tasks, "validate"));
        assertEquals("error: " + message + "\n", stderr().replace("\r", ""));
        assertEquals("", stdout());
    }

    // validate

    @Test
    void validateOk() throws Exception {
        assertEquals(0, run(diamond(), "validate"));
        assertEquals("OK\n", stdout());
        assertEquals("", stderr());
    }

    @Test
    void validateReportsEachError() throws Exception {
        String tasks = task("A", "", 1, "READY") + task("A", "", 1, "READY");
        bad(tasks, "duplicate id A");
        bad(task("A", "", 1, "READY").replace("parent: P0", "parent: GO"), "A: unknown parent GO");
        bad(task("A", "Q", 1, "READY"), "A: unknown dependency Q");
        bad(task("A", "P0", 1, "READY"), "A: unknown dependency P0");
        bad(task("A", "", 1, "WAT"), "A: invalid status WAT");
        bad(task("A", "", 1, "READY").replace("status: READY", "status: null"), "A: invalid status null");
        bad(task("A", "", -1, "READY"), "A: effort must be an integer >= 0");
        bad(task("A", "", 1, "READY").replace("effort: 1", "effort: lots"), "A: effort must be an integer >= 0");
        assertEquals(0, run(task("A", "", 0, "READY"), "validate"));
    }

    @Test
    void duplicateIdsAcrossKinds() throws Exception {
        bad(task("GO", "", 1, "READY"), "duplicate id GO");
        bad(task("P0", "", 1, "READY"), "duplicate id P0");
    }

    @Test
    void invalidGateStatus() throws Exception {
        Files.writeString(file, (HEAD + task("A", "", 1, "READY")).replace("status: OPEN", "status: SHUT"));
        assertEquals(1, go("validate"));
        assertEquals("error: GO: invalid gate status SHUT\n", stderr());
    }

    @Test
    void cycleIsReportedOnce() throws Exception {
        String tasks = task("X", "A", 1, "BLOCKED") + task("A", "B", 1, "BLOCKED") + task("B", "C", 1, "BLOCKED")
                + task("C", "A", 1, "BLOCKED");
        bad(tasks, "cycle: A -> B -> C -> A");
        bad(task("S", "S", 1, "BLOCKED"), "cycle: S -> S");
    }

    @Test
    void sharedDependenciesAreNotCycles() throws Exception {
        assertEquals(0, run(diamond(), "validate"));
        assertEquals(0, run(task("A", "", 1, "DONE") + task("B", "A", 1, "READY") + task("C", "A, B", 1, "READY"),
                "validate"));
    }

    // critical-path, report

    @Test
    void criticalPath() throws Exception {
        assertEquals(0, run(diamond(), "critical-path"));
        assertEquals("remaining: 7\ncritical: A -> B -> D\nfloat C 2\nfloat X 5\n", stdout());
    }

    @Test
    void finishedTasksCostNothing() throws Exception {
        String t = task("A", "", 2, "DONE") + task("B", "A", 3, "CANCELLED") + task("C", "B", 4, "DEFERRED_WITH_REASON")
                + task("D", "C", 1, "REVIEW");
        assertEquals(0, run(t, "critical-path"));
        assertEquals("remaining: 1\ncritical: D\n", stdout());
    }

    @Test
    void emptyGraphHasNothingRemaining() throws Exception {
        assertEquals(0, run("  []\n", "critical-path"));
        assertEquals("remaining: 0\ncritical: \n", stdout());
    }

    @Test
    void dependenciesMayBeListedAfterDependents() throws Exception {
        assertEquals(0, run(task("B", "A", 3, "BLOCKED") + task("A", "", 2, "READY"), "critical-path"));
        assertEquals("remaining: 5\ncritical: A -> B\n", stdout());
    }

    @Test
    void longLinesAreNotWrapped() throws Exception {
        String title = "word ".repeat(40).trim();
        assertEquals(0, run("  []\n", "add-child", "P0", title, "1"));
        assertTrue(saved().contains("title: " + title + "\n"), saved());
    }

    @Test
    void parallelChainsOfEqualLengthAreBothCritical() throws Exception {
        String t = task("A", "", 3, "READY") + task("B", "", 3, "READY") + task("C", "", 1, "READY");
        assertEquals(0, run(t, "critical-path"));
        assertEquals("remaining: 3\ncritical: A -> B\nfloat C 2\n", stdout());
    }

    @Test
    void report() throws Exception {
        String t = diamond() + lease("R", "", 1, "RECOVERING", "null", 1, false) + task("F", "", 1, "FAILED")
                + lease("W", "", 0, "EXTERNAL_WAIT", "null", 0, true);
        assertEquals(0, run(t, "report"));
        assertEquals("""
                tasks: BLOCKED=4 READY=1 RECOVERING=1 FAILED=1 EXTERNAL_WAIT=1
                critical path: 7 points: A -> B -> D
                READY: A
                EXTERNAL_WAIT: W
                RECOVERING: R
                FAILED: F
                """, stdout());
    }

    // next

    @Test
    void nextPromotesAndSortsByFloatThenId() throws Exception {
        String t = task("A", "GR", 2, "DONE") + task("B", "A", 3, "BLOCKED") + task("C", "A", 1, "BLOCKED")
                + task("Z", "A", 3, "BLOCKED") + lease("X", "A, GR", 0, "BLOCKED", "null", 0, true)
                + task("D", "B, C", 2, "BLOCKED") + task("G", "GO", 1, "BLOCKED") + task("H", "B", 1, "BLOCKED")
                + task("G2", "GR", 1, "BLOCKED");
        assertEquals(0, run(t, "next"));
        assertEquals("B float=0\nC float=2\nZ float=2\nG2 float=4\n", stdout());
        assertTrue(saved().contains("status: EXTERNAL_WAIT"));
    }

    @Test
    void nextPromotesExternalToWaitAndLeavesUnsatisfied() throws Exception {
        String t = task("A", "GR", 2, "DONE") + lease("X", "A", 0, "BLOCKED", "null", 0, true)
                + task("G", "GO", 1, "BLOCKED") + task("R", "A", 1, "RUNNING") + task("H", "R", 1, "BLOCKED");
        assertEquals(0, run(t, "next"));
        assertEquals("", stdout());
        String s = saved();
        assertTrue(s.contains("id: X\n    parent: P0\n    title: t-X\n    depends_on: [A]\n    effort: 0\n    status: EXTERNAL_WAIT"), s);
        assertTrue(s.contains("id: G\n    parent: P0\n    title: t-G\n    depends_on: [GO]\n    effort: 1\n    status: BLOCKED"), s);
        assertTrue(s.contains("id: H\n    parent: P0\n    title: t-H\n    depends_on: [R]\n    effort: 1\n    status: BLOCKED"), s);
    }

    @Test
    void nextOrdersByFloatBeforeId() throws Exception {
        String t = task("A", "", 1, "DONE") + task("Q", "A", 1, "BLOCKED") + task("R", "A", 5, "BLOCKED");
        assertEquals(0, run(t, "next"));
        assertEquals("R float=0\nQ float=4\n", stdout());
    }

    @Test
    void nextPrintsReadyTasks() throws Exception {
        assertEquals(0, run(diamond(), "next"));
        assertEquals("A float=0\n", stdout());
    }

    @Test
    void nextRefusesInvalidGraph() throws Exception {
        assertEquals(1, run(task("A", "Q", 1, "BLOCKED"), "next"));
    }

    // claim, heartbeat

    @Test
    void claim() throws Exception {
        assertEquals(0, run(diamond(), "claim", "A", "agent-c", "--branch", "feat/x", "--base", "deadbee"));
        String s = saved();
        assertTrue(s.contains("status: RUNNING\n    external: false\n    owner: agent-c\n    branch: feat/x\n"
                + "    base_commit: deadbee\n    head_commit: null\n    lease_expires_at: '2026-01-01T00:30:00Z'\n"), s);
    }

    @Test
    void claimRequiresBase() throws Exception {
        assertEquals(1, run(diamond(), "claim", "A", "o"));
        assertEquals("error: claim requires --base <sha>\n", stderr());
        assertEquals(1, go("claim", "A", "o", "--base", "zz"));
        assertEquals(0, go("claim", "A", "o", "--base", "deadbee"));
        assertTrue(saved().contains("owner: o\n    branch: null\n    base_commit: deadbee\n"));
    }

    @Test
    void claimRefusals() throws Exception {
        assertEquals(1, run(diamond(), "claim", "B", "o"));
        assertEquals("error: B is not READY\n", stderr());
        assertEquals(1, go("claim", "Q", "o"));
        assertEquals("error: unknown task Q\n", stderr());
        assertEquals(1, go("claim", "A"));
        assertEquals("error: missing arguments\n", stderr());
        assertTrue(saved().contains("status: READY"));
    }

    @Test
    void heartbeatExtendsLeaseForLeasedStatuses() throws Exception {
        for (String s : new String[] {"RUNNING", "TESTING", "FIXING"}) {
            assertEquals(0, run(lease("A", "", 1, s, "'2020-01-01T00:00:00Z'", 0, false), "heartbeat", "A"));
            assertTrue(saved().contains("lease_expires_at: '2026-01-01T00:30:00Z'"), s);
        }
    }

    @Test
    void heartbeatRefusesOtherStatuses() throws Exception {
        for (String s : new String[] {"READY", "REVIEW", "BLOCKED", "DONE"}) {
            assertEquals(1, run(task("A", "", 1, s), "heartbeat", "A"), s);
            assertEquals("error: A holds no lease\n", stderr());
        }
        assertEquals(1, go("heartbeat"));
    }

    // status

    @Test
    void statusSetsAndRefuses() throws Exception {
        assertEquals(0, run(task("A", "", 1, "READY"), "status", "A", "REVIEW"));
        assertTrue(saved().contains("status: REVIEW"));
        assertEquals(1, go("status", "A", "DONE"));
        assertEquals("error: use complete to mark DONE\n", stderr());
        assertEquals(1, go("status", "A", "NOPE"));
        assertTrue(saved().contains("status: REVIEW"));
        assertEquals(1, go("status", "A"));
    }

    @Test
    void statusReadyNeedsSatisfiedDependencies() throws Exception {
        assertEquals(1, run(task("A", "GO", 1, "BLOCKED"), "status", "A", "READY"));
        assertEquals("error: A has unmet dependencies\n", stderr());
        assertEquals(0, run(task("A", "GR", 1, "BLOCKED"), "status", "A", "READY"));
        assertTrue(saved().contains("status: READY"));
    }

    @Test
    void statusLeasedNeedsOwnerAndRefreshesLease() throws Exception {
        for (String s : new String[] {"RUNNING", "TESTING", "FIXING"}) {
            assertEquals(1, run(task("A", "", 1, "REVIEW"), "status", "A", s), s);
            assertEquals("error: A has no owner; use claim\n", stderr());
            Files.writeString(file, HEAD + task("A", "", 1, "REVIEW").replace("owner: null", "owner: o"));
            assertEquals(0, go("status", "A", s), s);
            assertTrue(saved().contains("status: " + s + "\n"), s);
            assertTrue(saved().contains("lease_expires_at: '2026-01-01T00:30:00Z'"), s);
        }
    }

    @Test
    void statusNonLeasedKeepsLease() throws Exception {
        assertEquals(0, run(lease("A", "", 1, "RUNNING", "'2020-01-01T00:00:00Z'", 0, false), "status", "A", "REVIEW"));
        assertTrue(saved().contains("lease_expires_at: '2020-01-01T00:00:00Z'"));
    }

    // complete

    void gate(String text) throws Exception {
        Files.createDirectories(dir.resolve("reports"));
        Files.writeString(dir.resolve("reports/A-gate.log"), "[INFO] BUILD SUCCESS\n");
        Files.writeString(dir.resolve("reports/A-gate.txt"), !text.startsWith("GATE PASS") ? text
                : text.lines().findFirst().get() + "\nLOG-SHA256 " + LOG_HASH + "\n");
    }

    static final String LOG_HASH = "fd4bd3858eb812dcfe84c040454751b48f7a776ca8bf76da3b51c2d0cf0f8739";

    @Test
    void completeHappyPath() throws Exception {
        commits.add(SHA);
        ancestry.add(SHA + ">HEAD");
        ancestry.add(BASE + ">" + SHA);
        gate("GATE PASS " + SHA + "\nmore detail\n");
        assertEquals(0, run(lease("A", "", 1, "REVIEW", "'2026-01-01T00:00:00Z'", 0, false), "complete", "A", SHA));
        String s = saved();
        assertTrue(s.contains("status: DONE"), s);
        assertTrue(s.contains("head_commit: " + SHA + "\n    lease_expires_at: null\n"), s);
    }

    @Test
    void completeRefusals() throws Exception {
        commits.add(SHA);
        ancestry.add(SHA + ">HEAD");
        ancestry.add(BASE + ">" + SHA);
        String t = task("A", "", 1, "REVIEW");
        Files.writeString(file, HEAD + t);
        assertEquals(1, go("complete", "A", SHA));
        assertTrue(stderr().contains("must start with 'GATE PASS " + SHA + "'"), stderr());
        gate("GATE FAIL " + SHA + "\n");
        assertEquals(1, go("complete", "A", SHA));
        gate("");
        assertEquals(1, go("complete", "A", SHA));
        gate("GATE PASS abc1235\n");
        assertEquals(1, go("complete", "A", SHA));
        gate("GATE PASS " + SHA + "\n");
        assertEquals(1, go("complete", "A", "zzzzzzz"));
        assertEquals("error: not a commit sha: zzzzzzz\n", stderr());
        assertEquals(1, go("complete", "A", "-x"));
        assertEquals(1, go("complete", "A", "abc123"));
        assertEquals(1, go("complete", "A"));
        commits.clear();
        assertEquals(1, go("complete", "A", SHA));
        assertEquals("error: commit not found: " + SHA + "\n", stderr());
        assertTrue(saved().contains("status: REVIEW"));
    }

    @Test
    void completeRefusesWrongStatusUnmetDepsMissingLogNotOnHeadBadBase() throws Exception {
        commits.add(SHA);
        ancestry.add(SHA + ">HEAD");
        ancestry.add(BASE + ">" + SHA);
        gate("GATE PASS " + SHA + "\n");
        for (String s : new String[] {"BLOCKED", "READY", "DONE", "RECOVERING"}) {
            assertEquals(1, run(task("A", "", 1, s), "complete", "A", SHA), s);
            assertEquals("error: A is " + s + ", not in progress\n", stderr());
        }
        for (String s : new String[] {"RUNNING", "TESTING", "REVIEW", "FIXING"}) {
            assertEquals(0, run(task("A", "", 1, s), "complete", "A", SHA), s);
        }
        assertEquals(1, run(task("A", "GO", 1, "REVIEW"), "complete", "A", SHA));
        assertEquals("error: A has unmet dependencies\n", stderr());
        assertEquals(0, run(task("A", "GR", 1, "REVIEW"), "complete", "A", SHA));
        String t = task("A", "", 1, "REVIEW");
        Files.writeString(file, HEAD + t);
        Files.delete(dir.resolve("reports/A-gate.log"));
        assertEquals(1, go("complete", "A", SHA));
        assertTrue(stderr().contains("must contain 'BUILD SUCCESS'"), stderr());
        Files.writeString(dir.resolve("reports/A-gate.log"), "BUILD FAILURE\n");
        assertEquals(1, go("complete", "A", SHA));
        gate("GATE PASS " + SHA + "\n");
        ancestry.clear();
        assertEquals(1, go("complete", "A", SHA));
        assertEquals("error: " + SHA + " is not on HEAD\n", stderr());
        ancestry.add(SHA + ">HEAD");
        Files.writeString(file, HEAD + t);
        assertEquals(1, go("complete", "A", SHA));
        assertEquals("error: base_commit 1111111 is not a strict ancestor of " + SHA + "\n", stderr());
        ancestry.add(BASE + ">" + SHA);
        ancestry.add(SHA + ">" + BASE); // base == sha style cycle: not strict
        assertEquals(1, go("complete", "A", SHA));
        ancestry.remove(SHA + ">" + BASE);
        Files.writeString(file, HEAD + t.replace("base_commit: 1111111", "base_commit: null"));
        assertEquals(1, go("complete", "A", SHA));
        assertEquals("error: base_commit null is not a strict ancestor of " + SHA + "\n", stderr());
        Files.writeString(file, HEAD + t.replace("base_commit: 1111111", "base_commit: --x"));
        assertEquals(1, go("complete", "A", SHA));
        Files.writeString(file, HEAD + t);
        assertEquals(0, go("complete", "A", SHA));
    }

    @Test
    void completeChecksLogHash() throws Exception {
        commits.add(SHA);
        ancestry.add(SHA + ">HEAD");
        ancestry.add(BASE + ">" + SHA);
        Files.writeString(file, HEAD + task("A", "", 1, "REVIEW"));
        gate("GATE PASS " + SHA + "\n");
        Path txt = dir.resolve("reports/A-gate.txt");
        Files.writeString(txt, "GATE PASS " + SHA + "\n");
        assertEquals(1, go("complete", "A", SHA));
        assertTrue(stderr().contains("line 2 must be 'LOG-SHA256 " + LOG_HASH + "'"), stderr());
        Files.writeString(txt, "GATE PASS " + SHA + "\nLOG-SHA256 " + "0".repeat(64) + "\n");
        assertEquals(1, go("complete", "A", SHA));
        gate("GATE PASS " + SHA + "\n");
        Files.writeString(dir.resolve("reports/A-gate.log"), "[INFO] BUILD SUCCESS\ntampered\n");
        assertEquals(1, go("complete", "A", SHA));
    }

    @Test
    void completeAcceptsFullLengthShaAndRejectsTooLong() throws Exception {
        String full = "a".repeat(40);
        commits.add(full);
        ancestry.add(full + ">HEAD");
        ancestry.add(BASE + ">" + full);
        gate("GATE PASS " + full + "\n");
        assertEquals(0, run(task("A", "", 1, "REVIEW"), "complete", "A", full));
        String tooLong = "a".repeat(41);
        gate("GATE PASS " + tooLong + "\n");
        assertEquals(1, go("complete", "A", tooLong));
    }

    @Test
    void completeReportsGitFailure() throws Exception {
        Cli broken = new Cli(Clock.systemUTC(), new Git() {
            public boolean commitExists(String sha) throws java.io.IOException {
                throw new java.io.IOException("no git");
            }

            public boolean isAncestor(String a, String b) {
                return true;
            }
        }, new PrintStream(out), new PrintStream(err));
        gate("GATE PASS " + SHA + "\n");
        Files.writeString(file, HEAD + task("A", "", 1, "REVIEW"));
        assertEquals(1, broken.run("--file", file.toString(), "complete", "A", SHA));
        assertEquals("error: no git\n", stderr());
    }

    // link

    @Test
    void linkAddsDependency() throws Exception {
        assertEquals(0, run(task("A", "", 1, "READY") + task("B", "", 1, "READY"), "link", "B", "A"));
        assertTrue(saved().contains("id: B\n    parent: P0\n    title: t-B\n    depends_on: [A]\n"), saved());
    }

    @Test
    void linkRefusesBadInputAndDoesNotSave() throws Exception {
        String t = task("A", "GR", 1, "READY") + task("B", "A", 1, "READY");
        assertEquals(1, run(t, "link", "B", "A"));
        assertEquals("error: B already depends on A\n", stderr());
        assertEquals(1, go("link", "A", "Q"));
        assertEquals("error: A: unknown dependency Q\n", stderr());
        assertEquals(1, go("link", "Q", "A"));
        assertEquals(1, go("link", "A", "B"));
        assertTrue(stderr().contains("cycle"), stderr());
        assertEquals(1, go("link", "A", "A"));
        assertEquals(1, go("link", "A"));
        assertEquals(HEAD + t, saved());
    }

    @Test
    void saveIsAtomicAndLeavesNoTempFile() throws Exception {
        assertEquals(0, run(task("A", "", 1, "READY"), "status", "A", "REVIEW"));
        try (var f = Files.list(dir)) {
            assertEquals(List.of("g.yaml"), f.map(p -> p.getFileName().toString()).toList());
        }
        Files.delete(file);
        Files.createDirectories(file.resolve("keep"));
        Graph g = Graph.load(dir.resolve("other.yaml").toFile().exists() ? file : writeOther());
        assertThrows(java.io.IOException.class, () -> g.save(file));
        try (var f = Files.list(dir)) {
            assertEquals(List.of("g.yaml", "other.yaml"), f.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    Path writeOther() throws Exception {
        Path o = dir.resolve("other.yaml");
        Files.writeString(o, HEAD + task("A", "", 1, "READY"));
        return o;
    }

    // add-child

    @Test
    void addChildTakesNextFreeNumber() throws Exception {
        String t = task("T05", "", 1, "DONE") + task("T02a", "", 1, "DONE") + task("T09-ENV", "", 1, "DONE")
                + task("T7x", "", 1, "DONE").replace("T7x", "T7");
        assertEquals(0, run(t, "add-child", "P0", "New thing", "3", "--deps", "T05,GR"));
        assertEquals("T08\n", stdout());
        String s = saved();
        assertTrue(s.contains("""
                  - id: T08
                    parent: P0
                    title: New thing
                    depends_on: [T05, GR]
                    effort: 3
                    status: BLOCKED
                    external: false
                    owner: null
                    branch: null
                    base_commit: null
                    head_commit: null
                    lease_expires_at: null
                    retry_count: 0
                """), s);
    }

    @Test
    void addChildWithoutDepsOnEmptyGraph() throws Exception {
        assertEquals(0, run("  []\n", "add-child", "P0", "First", "0"));
        assertEquals("T01\n", stdout());
        assertTrue(saved().contains("depends_on: []"));
    }

    @Test
    void addChildRefusesInvalidAndDoesNotSave() throws Exception {
        String t = task("T1", "", 1, "DONE");
        assertEquals(1, run(t, "add-child", "P9", "x", "1"));
        assertEquals("error: T02: unknown parent P9\n", stderr());
        assertEquals(1, go("add-child", "P0", "x", "-1"));
        assertEquals(1, go("add-child", "P0", "x", "1", "--deps", "nope"));
        assertEquals(1, go("add-child", "P0", "x", "many"));
        assertEquals(1, go("add-child", "P0", "x"));
        assertEquals(HEAD + t, saved());
    }

    // recover

    @Test
    void recoverExpiredLeases() throws Exception {
        String t = lease("A", "", 1, "RUNNING", "'2025-12-31T23:59:59Z'", 0, false)
                + lease("B", "", 1, "TESTING", "null", 2, false)
                + lease("C", "", 1, "FIXING", "'2026-01-01T00:00:00Z'", 0, false)
                + lease("D", "", 1, "RUNNING", "'2026-01-01T00:00:01Z'", 0, false)
                + lease("E", "", 1, "REVIEW", "null", 0, false);
        assertEquals(0, run(t, "recover"));
        assertEquals("A\nB\nC\n", stdout());
        String s = saved();
        assertTrue(s.contains("id: A\n    parent: P0\n    title: t-A\n    depends_on: []\n    effort: 1\n    status: RECOVERING"), s);
        assertTrue(s.contains("status: RECOVERING\n    external: false\n    owner: null\n    branch: null\n"
                + "    base_commit: 1111111\n    head_commit: null\n    lease_expires_at: null\n    retry_count: 3\n"), s);
        assertTrue(s.contains("id: D\n    parent: P0\n    title: t-D\n    depends_on: []\n    effort: 1\n    status: RUNNING"), s);
        assertTrue(s.contains("id: E\n    parent: P0\n    title: t-E\n    depends_on: []\n    effort: 1\n    status: REVIEW"), s);
        assertEquals(3, s.split("status: RECOVERING", -1).length - 1);
        assertTrue(s.contains("retry_count: 1\n"), s);
    }

    // dispatcher

    @Test
    void usageErrors() throws Exception {
        Files.writeString(file, HEAD + "  []\n");
        assertEquals(1, cli.run("--file", file.toString()));
        assertEquals("error: usage: taskctl [--file f] <command> [args]\n", stderr());
        err.reset();
        assertEquals(1, cli.run("--file", file.toString(), "bogus"));
        assertEquals("error: unknown command bogus\n", stderr());
        err.reset();
        assertEquals(1, cli.run("validate", "--file"));
        assertEquals("error: missing value for --file\n", stderr());
    }

    @Test
    void missingFileMentionsDefaultPath() {
        assertEquals(1, cli.run("validate"));
        assertTrue(stderr().contains("docs/execution/task-graph.yaml"), stderr());
        assertFalse(stderr().isEmpty());
    }
}
