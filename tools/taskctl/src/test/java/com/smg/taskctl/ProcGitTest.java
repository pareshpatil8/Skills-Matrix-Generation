package com.smg.taskctl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcGitTest {
    @TempDir
    Path repo;

    private String git(String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        assertEquals(0, p.waitFor(), out);
        return out;
    }

    @Test
    void findsCommitsOnly() throws Exception {
        git("init", "-q");
        git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "x");
        String sha = git("rev-parse", "HEAD");
        ProcGit g = new ProcGit(repo);
        assertTrue(g.commitExists(sha));
        assertTrue(g.commitExists(sha.substring(0, 7)));
        assertFalse(g.commitExists("1234567"));
    }

    @Test
    void ancestry() throws Exception {
        git("init", "-q");
        git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "x");
        String a = git("rev-parse", "HEAD");
        git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "y");
        String b = git("rev-parse", "HEAD");
        ProcGit g = new ProcGit(repo);
        assertTrue(g.isAncestor(a, b));
        assertTrue(g.isAncestor(b, b));
        assertFalse(g.isAncestor(b, a));
        assertTrue(g.isAncestor(a, "HEAD"));
    }

    @Test
    void failsWhenGitCannotRun() {
        assertThrows(IOException.class, () -> new ProcGit(repo.resolve("missing")).commitExists("abcdef0"));
    }
}
