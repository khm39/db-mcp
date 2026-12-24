package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.config.Home;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/** Reading the arguments, and the guidance after a mistake. */
class CliTest {
    @TempDir Path dir;

    private record Result(int exit, String out, String err) {}

    private Result run(String... args) {
        StringWriter out = new StringWriter(), err = new StringWriter();
        CommandLine c = Cli.commandLine(new Context(new Home(dir.resolve("home")))).setOut(new PrintWriter(out, true)).setErr(new PrintWriter(err, true));
        return new Result(c.execute(args), out.toString(), err.toString());
    }

    private void wrong(String message, String usage, String... args) {
        Result r = run(args);
        assertEquals(1, r.exit);
        assertTrue(r.err.startsWith(message), r.err);
        assertTrue(r.err.contains("Usage: db-mcp" + usage), r.err);
    }

    @Test void everyCommandShowsHelp() {
        assertTrue(run().out.contains("Commands:"));
        for (String[] args : new String[][] {{"--help"}, {"setup", "-h"}, {"connection", "review", "--help"}, {"driver", "add", "--help"}, {"log", "--help"}}) {
            Result r = run(args);
            assertEquals(0, r.exit);
            assertTrue(r.out.startsWith("Usage: db-mcp"), r.out);
        }
    }

    @Test void mistakesAreExplained() throws Exception {
        wrong("Unknown argument: conection", "", "conection", "list");
        wrong("Unknown argument: --dat", " log", "log", "--dat", "2026-12-24");
        wrong("Missing argument: <name>", " connection write", "connection", "write");
        wrong("Missing argument: --connection", " log", "log", "--connection");
        wrong("Missing argument: <jar>", " driver add", "driver", "add");
        wrong("Invalid value: --date yesterday", " log", "log", "--date", "yesterday");
        wrong("Invalid value: --environment prod\nAvailable values: development, staging, production", " connection add", "connection", "add", "--environment", "prod");
        wrong("Unknown argument: --password", " connection add", "connection", "add", "--password", "x");
        Path values = Files.writeString(dir.resolve("values"), "--check");
        wrong("Unknown argument: @" + values, " setup", "setup", "@" + values);
        wrong("Some of these arguments cannot be used together", " setup", "setup", "--check", "--remove");
        wrong("Give a command to run", " driver", "driver");
        assertFalse(Files.exists(dir.resolve("home")), "a mistake creates nothing");
    }

    @Test void completionKnowsTheCommands() {
        String script = run("completion").out;
        assertTrue(script.contains("review") && script.contains("--write-test"), script);
    }

    /** If a shell variable name had a character that the shell does not allow, just loading the script would be a syntax error. */
    @Test void completionUsesOnlyNamesTheShellAccepts() {
        String script = run("completion").out;
        assertTrue(script.contains("(\"claude-code\" \"claude-desktop\" \"other\")"), script);
        assertFalse(script.matches("(?s).*\\P{ASCII}\\w*_args.*"), script);
    }
}
