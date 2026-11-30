package com.smg.taskctl;

import java.nio.file.Path;

/** Asks the real git binary; sha must already be validated as hex. */
public record ProcGit(Path dir) implements Git {
    @Override
    public boolean commitExists(String sha) throws Exception {
        Process p = new ProcessBuilder("git", "cat-file", "-e", sha + "^{commit}")
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        return p.waitFor() == 0;
    }
}
