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
 * Tries the confirmation form, "Allow for this session" and interrupting with Esc, end to end with the real Claude Code and a fake AI.
 * It needs claude and tmux, so it is not part of e2eTest. Run it before a release with ./gradlew claudeE2e.
 */
@Tag("claude")
class ClaudeCodeE2eTest {
    /** The words that the user types, and the tool that the AI then calls. */
    private static final Map<String, Call> CALLS = Map.of(
            "go", new Call("execute_sql_query", arguments("connectionId", "dev-ask", "queryText", "SELECT count(*) FROM orders")),
            "write", new Call("execute_sql_change", arguments("connectionId", "dev-ask", "queryText", "UPDATE orders SET status = 'claude' WHERE id = 2",
                    "expectedRowCount", 1, "reason", "end-to-end test")),
            "slow", new Call("execute_sql_change", arguments("connectionId", "dev-free", "queryText", "UPDATE orders SET status = 'slow' WHERE id = 3 AND pg_sleep(8) IS NOT NULL",
                    "expectedRowCount", 1, "reason", "test of stopping partway")));
    private static final Login READER = new Login("ro", "ro-secret-pw"), WRITER = new Login("rw", "rw-secret-pw");

    // Kept if a test fails, so that it can be investigated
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
                .findFirst().orElseThrow(() -> new AssertionError("The claude command was not found"));
    }

    /** Marks the first-time guide as done. The registration of the MCP server is the one that db-mcp setup wrote with the real claude mcp add. */
    private void skipWelcome(Path project) throws Exception {
        Path file = home.root.resolve(".claude.json");
        Map<String, Object> settings = UserHome.json(Files.readString(file));
        assertTrue(((Map<?, ?>) settings.get("mcpServers")).containsKey("db-mcp"), settings.toString());
        settings.putAll(Map.of("hasCompletedOnboarding", true, "theme", "dark", "customApiKeyResponses", Map.of("approved", List.of("sk-dummy"), "rejected", List.of()),
                "projects", Map.of(project.toString(), Map.of("hasTrustDialogAccepted", true, "hasCompletedProjectOnboarding", true))));
        Files.writeString(file, Frames.JSON.writeValueAsString(settings));
    }

    /** The record of the finished call, and the screen with the form before it was answered. */
    private record Asked(Map<String, Object> log, String form) {}

    /** Types the word to make the AI call a tool once, and answers the form that appears. */
    private Asked ask(String word, Choice choice) throws Exception {
        int before = home.log("dev-ask").size(), results = api.results.get();
        claude.say(word);
        String form = claude.answer(choice);
        return new Asked(finished(before, results), form);
    }

    /** Types the word to make the AI call a tool once, and checks that it ends without a form. */
    private Map<String, Object> withoutForm(String word) throws Exception {
        int before = home.log("dev-ask").size(), results = api.results.get();
        claude.say(word);
        claude.until("the call is recorded", () -> home.log("dev-ask").size() > before || claude.form());
        if (claude.form()) fail("The form appeared\n----\n" + claude.text());
        return finished(before, results);
    }

    /** Waits until the call is recorded and the AI repeats the result. */
    private Map<String, Object> finished(int before, int results) throws Exception {
        claude.until("the call is recorded", () -> home.log("dev-ask").size() > before);
        claude.until("the result reaches the AI", () -> api.results.get() > results);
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
        claude.until("the screen is cleared", () -> !claude.text().contains("RESULT"));
        Map<String, Object> cleared = ask("go", Choice.SESSION).log;
        assertEquals("session", cleared.get("decision"));
        assertNotEquals(allowed.get("claudeSessionId"), cleared.get("claudeSessionId"), "after /clear, it is another conversation");
        assertEquals("session", withoutForm("go").get("decision"));
    }

    @Test void formShowsHowManyRowsChange() throws Exception {
        Asked write = ask("write", Choice.ONCE);
        System.out.println(write.form);
        assertTrue(write.form.contains("Change data. 1 row"), write.form);
        assertEquals("once", write.log.get("decision"));
        assertEquals(true, write.log.get("committed"), write.log.toString());
        assertEquals(1, write.log.get("changedRows"), write.log.toString());
    }

    @Test void escapeStopsARunningChange() throws Exception {
        claude.say("slow");
        claude.until("the change starts", this::sleeping);
        long pressed = System.nanoTime();
        claude.keys("Escape");
        claude.until("the stop is recorded", () -> !home.log("dev-free").isEmpty());
        Duration took = Duration.ofNanos(System.nanoTime() - pressed);
        Map<String, Object> r = home.log("dev-free").getLast();
        assertEquals("CANCELLED", r.get("error"), r.toString());
        assertEquals(true, r.get("cancelRequested"), r.toString());
        assertNotEquals(true, r.get("committed"), r.toString());
        assertTrue(took.toSeconds() < 4, "time until it stopped: " + took);
    }

    /** Whether pg_sleep is running. */
    private boolean sleeping() throws Exception {
        try (Connection c = TestDb.PG.connect(url, WRITER.user(), WRITER.password()); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("SELECT 1 FROM pg_stat_activity WHERE datname = current_database() AND wait_event = 'PgSleep'")) {
            return r.next();
        }
    }
}
