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

/** 引数の解釈と、間違えたときの案内。 */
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
        assertTrue(r.err.contains("使い方: db-mcp" + usage), r.err);
    }

    @Test void helpIsJapaneseEverywhere() {
        assertTrue(run().out.contains("コマンド:"));
        for (String[] args : new String[][] {{"--help"}, {"setup", "-h"}, {"connection", "review", "--help"}, {"driver", "add", "--help"}, {"log", "--help"}}) {
            Result r = run(args);
            assertEquals(0, r.exit);
            assertTrue(r.out.startsWith("使い方: db-mcp"), r.out);
            assertFalse(r.out.contains("Usage"), r.out);
        }
    }

    @Test void mistakesAreExplained() throws Exception {
        wrong("知らない指定です: conection", "", "conection", "list");
        wrong("知らない指定です: --dat", " log", "log", "--dat", "2026-12-24");
        wrong("足りない指定があります: <名前>", " connection write", "connection", "write");
        wrong("足りない指定があります: --connection", " log", "log", "--connection");
        wrong("足りない指定があります: <jar>", " driver add", "driver", "add");
        wrong("値の形が違います: --date 昨日", " log", "log", "--date", "昨日");
        wrong("値の形が違います: --environment prod\n使える値: development、staging、production", " connection add", "connection", "add", "--environment", "prod");
        wrong("知らない指定です: --password", " connection add", "connection", "add", "--password", "x");
        Path values = Files.writeString(dir.resolve("values"), "--check");
        wrong("知らない指定です: @" + values, " setup", "setup", "@" + values);
        wrong("一緒には使えない指定があります", " setup", "setup", "--check", "--remove");
        wrong("続くコマンドを指定してください", " driver", "driver");
        assertFalse(Files.exists(dir.resolve("home")), "間違えたときは何も作らない");
    }

    @Test void completionKnowsTheCommands() {
        String script = run("completion").out;
        assertTrue(script.contains("review") && script.contains("--write-test"), script);
    }

    /** シェルの変数の名前に日本語が混ざると、読み込んだだけで構文エラーになる。 */
    @Test void completionUsesOnlyNamesTheShellAccepts() {
        String script = run("completion").out;
        assertTrue(script.contains("(\"claude-code\" \"claude-desktop\" \"other\")"), script);
        assertFalse(script.matches("(?s).*\\P{ASCII}\\w*_args.*"), script);
    }
}
