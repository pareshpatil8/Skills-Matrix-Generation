package com.smg.taskctl;

import java.nio.file.Path;

/** Asks the real git binary; shas must already be validated as hex. */
public record ProcGit(Path dir) implements Git {
    @Override
    public boolean commitExists(String sha) throws Exception {
        return run("cat-file", "-e", sha + "^{commit}");
    }

    @Override
    public boolean isAncestor(String a, String b) throws Exception {
        return run("merge-base", "--is-ancestor", a, b);
    }

    private boolean run(String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process p = new ProcessBuilder(cmd)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        return p.waitFor() == 0;
    }
}
