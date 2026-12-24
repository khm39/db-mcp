package com.kuraft.dbmcp.cli;

import static com.kuraft.dbmcp.cli.McpServer.arguments;
import static com.kuraft.dbmcp.cli.McpServer.rows;
import static com.kuraft.dbmcp.core.config.Environment.DEVELOPMENT;
import static com.kuraft.dbmcp.core.config.Environment.PRODUCTION;
import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.McpServer.Reply;
import com.kuraft.dbmcp.cli.McpServer.Running;
import com.kuraft.dbmcp.cli.McpServer.Turn;
import com.kuraft.dbmcp.cli.UserHome.Login;
import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The tools that change a database, and the confirmation form before a change. Each test uses a new database and server. */
class ChangeToolsE2eTest {
    private static final Login NOBODY = new Login("", null), READER = new Login("reader", "reader-pw"), SA = new Login("sa", "admin-pw");

    @TempDir Path dir;
    UserHome home;
    McpServer server;

    @BeforeEach void install() throws Exception { home = UserHome.installed(dir.resolve("home")); }

    @AfterEach void stop() { if (server != null) server.close(); }

    private void sqlite() throws Exception {
        UserHome.sqliteOrders(dir.resolve("app.db"));
        home.connection("dev-sqlite", DEVELOPMENT, TestDb.SQLITE, "jdbc:sqlite:" + dir.resolve("app.db"), NOBODY, NOBODY, UserHome.FREELY);
    }

    private void h2() throws Exception {
        home.connection("dev-h2", DEVELOPMENT, TestDb.H2, UserHome.h2(dir.resolve("h2db")), READER, SA, UserHome.FREELY);
    }

    private void postgres() throws Exception {
        home.connection("dev-pg", DEVELOPMENT, TestDb.PG, TestDb.freshPostgresUrl(), new Login("ro", "ro-secret-pw"), new Login("rw", "rw-secret-pw"), UserHome.CAREFULLY);
    }

    private static Map<String, Object> with(Map<String, Object> arguments, Object... more) {
        Map<String, Object> m = new LinkedHashMap<>(arguments);
        m.putAll(arguments(more));
        return m;
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev-sqlite", "dev-h2", "dev-h2server"})
    void previewThenChangeWithTheExpectedCount(String name) throws Exception {
        switch (name) {
            case "dev-sqlite" -> sqlite();
            case "dev-h2" -> h2();
            default -> home.h2Server(name, dir.resolve("h2server"), READER, SA, UserHome.FREELY);
        }
        String table = name.equals("dev-sqlite") ? "orders" : "t", column = name.equals("dev-sqlite") ? "memo" : "name";
        String look = "SELECT " + column + " FROM " + table + " WHERE id = 1";
        Map<String, Object> change = arguments("connectionId", name, "queryText", "UPDATE " + table + " SET " + column + " = ? WHERE id = ?", "queryParameters", List.of("変えた", 1));
        server = new McpServer(home);
        List<?> before = rows(server.query(name, look));

        Map<String, Object> preview = server.ok("preview_sql_change", change);
        assertEquals(1, preview.get("changedRowCount"), preview.toString());
        assertEquals(false, preview.get("committed"), preview.toString());
        assertEquals(1, ((List<?>) preview.get("sampleRows")).size(), preview.toString());
        assertFalse(preview.get("sampleRows").toString().contains("変えた"), "shows the row before the change");
        assertEquals(before, rows(server.query(name, look)), "a preview changes nothing");

        server.fails("ROW_COUNT_MISMATCH", "execute_sql_change", with(change, "expectedRowCount", 2, "reason", "test"));
        assertEquals(before, rows(server.query(name, look)), "nothing changes if the count is not as expected");
        server.fails("PREVIEW_REQUIRED", "execute_sql_change", with(change, "expectedRowCount", 1, "reason", "test"));
        server.ok("preview_sql_change", change);
        assertEquals(true, server.ok("execute_sql_change", with(change, "expectedRowCount", 1, "reason", "test")).get("committed"));
        assertEquals(List.of(List.of("変えた")), rows(server.query(name, look)));
        assertEquals(0, server.forms.size(), "this connection allows changes without confirmation");
    }

    @Test void severalParameterSetsAndTheLog() throws Exception {
        sqlite();
        server = new McpServer(home);
        Map<String, Object> r = server.ok("execute_sql_change", arguments("connectionId", "dev-sqlite", "queryText", "INSERT INTO orders (memo) VALUES (?)",
                "queryParameterSets", List.of(List.of("a"), List.of("b")), "expectedRowCount", 2, "reason", "test"));
        assertEquals(List.of(List.of(21), List.of(22)), ((Map<?, ?>) r.get("generatedKeys")).get("rows"), r.toString());
        server.fails("INVALID_ARGUMENT", "execute_sql_change", arguments("connectionId", "dev-sqlite", "queryText", "DELETE FROM orders WHERE id = 1", "reason", "x"));
        server.fails("INVALID_ARGUMENT", "execute_sql_change", arguments("connectionId", "dev-sqlite", "queryText", "DELETE FROM orders WHERE id = ?",
                "queryParameterSets", List.of(1), "expectedRowCount", 1, "reason", "x"));

        String log = home.withoutTerminal("log", "--connection", "dev-sqlite").out();
        assertTrue(log.contains("Reason: test") && log.contains("changed rows: 2") && log.contains("Parameters and earlier rows: ~/.db-mcp/changes/"), log);
        assertFalse(log.contains("before its end was recorded"), log);
    }

    @Test void riskyChangesAskEveryTime() throws Exception {
        sqlite();
        h2();
        server = new McpServer(home);
        server.fails("APPROVAL_DECLINED", "execute_sql_change", arguments("connectionId", "dev-sqlite", "queryText", "DELETE FROM orders", "expectedRowCount", 20, "reason", "x"));
        assertEquals(1, server.forms.size());
        assertTrue(server.forms.getLast().message().contains("20 rows"), server.forms.getLast().message());
        assertEquals(List.of(List.of(20)), rows(server.query("dev-sqlite", "SELECT count(*) FROM orders")));

        server.fails("PREVIEW_UNAVAILABLE", "preview_sql_change", arguments("connectionId", "dev-h2", "queryText", "DROP TABLE t"));
        server.fails("APPROVAL_DECLINED", "execute_sql_change", arguments("connectionId", "dev-h2", "queryText", "DROP TABLE t", "reason", "x"));
        assertEquals(2, server.forms.size());
        assertTrue(server.forms.getLast().message().contains(" lost. Cannot undo"), server.forms.getLast().message());
        assertEquals(1, rows(server.query("dev-h2", "SELECT id FROM t")).size());
    }

    @Test void readOnlyProductionRefusesWithoutAsking() throws Exception {
        home.connection("prod", PRODUCTION, TestDb.PG, TestDb.PG.url(), new Login("ro", "ro-secret-pw"), null, UserHome.READ_ONLY);
        server = new McpServer(home);
        server.fails("NOT_PERMITTED", "execute_sql_change", arguments("connectionId", "prod", "queryText", "DELETE FROM orders WHERE id = 1", "expectedRowCount", 1, "reason", "x"));
        assertEquals(0, server.forms.size());
    }

    private static final Map<String, Object> ONE_ORDER = arguments("connectionId", "dev-pg", "queryText", "UPDATE orders SET status = 'e2e' WHERE id = 1", "expectedRowCount", 1, "reason", "test change");

    @Test void allowingForTheSessionAsksOnlyOnce() throws Exception {
        postgres();
        server = new McpServer(home);
        server.reply = Reply.SESSION;
        server.ok("execute_sql_change", ONE_ORDER, new Turn("w1", "W"));
        assertEquals(1, server.forms.size());
        assertEquals(List.of("once", "session", "deny"), McpServer.choices(server.forms.getFirst()));
        server.ok("execute_sql_change", ONE_ORDER, new Turn("w2", "W"));
        assertEquals(1, server.forms.size(), "does not ask during the session");

        server.fails("TOO_MANY_ROWS", "execute_sql_change", with(ONE_ORDER, "queryText", "UPDATE orders SET status = 'e2e'", "expectedRowCount", 5000), new Turn("w3", "W"));
        assertEquals(1, server.forms.size(), "does not bother a person with a change over the limit");

        List<Path> kept = UserHome.files(home.dbmcp().home.changes());
        assertEquals(2, kept.size(), kept.toString());
        List<String> lines = Files.readAllLines(kept.getFirst());
        assertEquals("dev-pg", UserHome.json(lines.get(0)).get("connection"), lines.toString());
        assertFalse(((List<?>) UserHome.json(lines.get(1)).get("columns")).isEmpty(), lines.toString());
        assertTrue(lines.get(2).startsWith("[1,"), "the row before the change: " + lines);
    }

    /** Pressing Esc without answering the form changes nothing and leaves no file for the form. */
    @Test void escapeWhileTheFormIsOpen() throws Exception {
        postgres();
        server = new McpServer(home);
        server.reply = Reply.IGNORE;
        Running waiting = server.start("execute_sql_change", ONE_ORDER);
        Await.until("the form appears", () -> {
            // If it has ended with an error, show why instead of waiting any longer
            assertFalse(waiting.answered(), () -> "answered without showing the form: " + waiting.text());
            return server.forms.size() == 1;
        });
        waiting.cancel();
        Await.until("the stop is recorded", () -> !home.log("dev-pg").isEmpty());
        Map<String, Object> r = home.log("dev-pg").getLast();
        assertEquals("CANCELLED", r.get("error"), r.toString());
        assertEquals(true, r.get("cancelRequested"), r.toString());
        assertNotEquals(true, r.get("committed"), r.toString());
        try (Stream<Path> pending = Files.list(home.dbmcp().home.pending())) {
            assertEquals(List.of(), pending.toList());
        }
        assertFalse(waiting.answered(), "an interrupted request gets no reply");
    }
}
