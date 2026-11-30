package com.smg.taskctl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {
    @TempDir
    Path dir;

    @Test
    void passesExitCodeAndPrints() throws Exception {
        Path f = dir.resolve("g.yaml");
        Files.writeString(f, CliTest.HEAD + CliTest.task("A", "", 1, "READY"));
        List<Integer> codes = new ArrayList<>();
        PrintStream real = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Cli.exit = codes::add;
        System.setOut(new PrintStream(out));
        try {
            Cli.main(new String[] {"--file", f.toString(), "validate"});
            Cli.main(new String[] {"--file", f.toString(), "claim", "Q", "o"});
        } finally {
            System.setOut(real);
            Cli.exit = System::exit;
        }
        assertEquals(List.of(0, 1), codes);
        assertEquals("OK\n", out.toString().replace("\r", ""));
    }
}
