package com.kuraft.dbmcp.cli;

import static com.kuraft.dbmcp.cli.McpServer.arguments;
import static com.kuraft.dbmcp.core.config.Environment.DEVELOPMENT;
import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.ClaudeCodeScreen.Choice;
import com.kuraft.dbmcp.cli.FakeAnthropicApi.Call;
import com.kuraft.dbmcp.cli.UserHome.Login;
import com.kuraft.dbmcp.core.worker.TestDb;
import com.kuraft.dbmcp.wire.Frames;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

/**
 * 本物のClaude Codeと偽のAIで、確認フォーム、「このセッション中は許可」、Escでの中断を通しで試す。
 * claude と tmux が要るので e2eTest には入れず、リリースの前に ./gradlew claudeE2e で流す。
 */
@Tag("claude")
class ClaudeCodeE2eTest {
    /** 利用者が打つ言葉と、それでAIが呼ぶツール。 */
    private static final Map<String, Call> CALLS = Map.of(
            "go", new Call("execute_sql_query", arguments("connectionId", "dev-ask", "queryText", "SELECT count(*) FROM orders")),
            "write", new Call("execute_sql_change", arguments("connectionId", "dev-ask", "queryText", "UPDATE orders SET status = 'claude' WHERE id = 2",
                    "expectedRowCount", 1, "reason", "通しの試験")),
            "slow", new Call("execute_sql_change", arguments("connectionId", "dev-free", "queryText", "UPDATE orders SET status = 'slow' WHERE id = 3 AND pg_sleep(8) IS NOT NULL",
                    "expectedRowCount", 1, "reason", "途中で止める試験")));
    private static final Login READER = new Login("ro", "ro-secret-pw"), WRITER = new Login("rw", "rw-secret-pw");

    // 失敗したときは、調べられるように残す
    @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path dir;
    String url;
    UserHome home;
    FakeAnthropicApi api;
    ClaudeCodeScreen claude;

    @BeforeEach void start() throws Exception {
        url = TestDb.freshPostgresUrl();
        home = new UserHome(dir.resolve("home"), claudeDirectory());
        home.registerWithClaudeCode();
        home.connection("dev-ask", DEVELOPMENT, TestDb.PG, url, READER, WRITER, UserHome.ALWAYS_ASK);
        home.connection("dev-free", DEVELOPMENT, TestDb.PG, url, READER, WRITER, UserHome.FREELY);
        Path project = Files.createDirectories(dir.resolve("project"));
        skipWelcome(project);
        api = new FakeAnthropicApi(CALLS, dir.resolve("api.jsonl"));
        Map<String, String> environment = home.environment();
        environment.putAll(Map.of("TERM", "xterm-256color", "ANTHROPIC_BASE_URL", api.url(), "ANTHROPIC_API_KEY", "sk-dummy", "DISABLE_AUTOUPDATER", "1",
                "ENABLE_TOOL_SEARCH", "false", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"));
        claude = new ClaudeCodeScreen(environment, project);
    }

    @AfterEach void stop() throws Exception {
        if (claude != null) claude.close();
        if (api != null) api.close();
    }

    private static Path claudeDirectory() {
        return Stream.of(System.getenv("PATH").split(File.pathSeparator)).map(Path::of).filter(d -> Files.isExecutable(d.resolve("claude")))
                .findFirst().orElseThrow(() -> new AssertionError("claude コマンドが見つからない"));
    }

    /** 初回の案内を済ませたことにする。MCPサーバーの登録は、db-mcp setup が本物の claude mcp add で書いたものを、そのまま使う。 */
    private void skipWelcome(Path project) throws Exception {
        Path file = home.root.resolve(".claude.json");
        Map<String, Object> settings = UserHome.json(Files.readString(file));
        assertTrue(((Map<?, ?>) settings.get("mcpServers")).containsKey("db-mcp"), settings.toString());
        settings.putAll(Map.of("hasCompletedOnboarding", true, "theme", "dark", "customApiKeyResponses", Map.of("approved", List.of("sk-dummy"), "rejected", List.of()),
                "projects", Map.of(project.toString(), Map.of("hasTrustDialogAccepted", true, "hasCompletedProjectOnboarding", true))));
        Files.writeString(file, Frames.JSON.writeValueAsString(settings));
    }

    /** 終わった呼び出しの記録と、答える前のフォームの画面。 */
    private record Asked(Map<String, Object> log, String form) {}

    /** 言葉を打ってツールを1回呼ばせ、出たフォームに答える。 */
    private Asked ask(String word, Choice choice) throws Exception {
        int before = home.log("dev-ask").size(), results = api.results.get();
        claude.say(word);
        String form = claude.answer(choice);
        return new Asked(finished(before, results), form);
    }

    /** 言葉を打ってツールを1回呼ばせ、フォームが出ずに終わることを確かめる。 */
    private Map<String, Object> withoutForm(String word) throws Exception {
        int before = home.log("dev-ask").size(), results = api.results.get();
        claude.say(word);
        claude.until("呼び出しを記録する", () -> home.log("dev-ask").size() > before || claude.form());
        if (claude.form()) fail("フォームが出てしまった\n----\n" + claude.text());
        return finished(before, results);
    }

    /** 呼び出しが記録され、AIが結果を復唱するまで待つ。 */
    private Map<String, Object> finished(int before, int results) throws Exception {
        claude.until("呼び出しを記録する", () -> home.log("dev-ask").size() > before);
        claude.until("AIに結果が届く", () -> api.results.get() > results);
        return home.log("dev-ask").getLast();
    }

    @Test void sessionPermissionLastsUntilClear() throws Exception {
        assertEquals("declined", ask("go", Choice.DENY).log.get("decision"));
        assertEquals("once", ask("go", Choice.ONCE).log.get("decision"));
        Map<String, Object> allowed = ask("go", Choice.SESSION).log, next = withoutForm("go");
        assertEquals("session", allowed.get("decision"));
        assertEquals("session", next.get("decision"));
        assertEquals(allowed.get("claudeSessionId"), next.get("claudeSessionId"));

        claude.say("/clear");
        claude.until("画面が空になる", () -> !claude.text().contains("RESULT"));
        Map<String, Object> cleared = ask("go", Choice.SESSION).log;
        assertEquals("session", cleared.get("decision"));
        assertNotEquals(allowed.get("claudeSessionId"), cleared.get("claudeSessionId"), "/clear のあとは、別の会話");
        assertEquals("session", withoutForm("go").get("decision"));
    }

    @Test void formShowsHowManyRowsChange() throws Exception {
        Asked write = ask("write", Choice.ONCE);
        System.out.println(write.form);
        assertTrue(write.form.contains("データを変えます。1 行"), write.form);
        assertEquals("once", write.log.get("decision"));
        assertEquals(true, write.log.get("committed"), write.log.toString());
        assertEquals(1, write.log.get("changedRows"), write.log.toString());
    }

    @Test void escapeStopsARunningChange() throws Exception {
        claude.say("slow");
        claude.until("変更が始まる", this::sleeping);
        long pressed = System.nanoTime();
        claude.keys("Escape");
        claude.until("止まったことを記録する", () -> !home.log("dev-free").isEmpty());
        Duration took = Duration.ofNanos(System.nanoTime() - pressed);
        Map<String, Object> r = home.log("dev-free").getLast();
        assertEquals("CANCELLED", r.get("error"), r.toString());
        assertEquals(true, r.get("cancelRequested"), r.toString());
        assertNotEquals(true, r.get("committed"), r.toString());
        assertTrue(took.toSeconds() < 4, "止まるまでに " + took);
    }

    /** pg_sleep の途中かどうか。 */
    private boolean sleeping() throws Exception {
        try (Connection c = TestDb.PG.connect(url, WRITER.user(), WRITER.password()); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("SELECT 1 FROM pg_stat_activity WHERE datname = current_database() AND wait_event = 'PgSleep'")) {
            return r.next();
        }
    }
}
