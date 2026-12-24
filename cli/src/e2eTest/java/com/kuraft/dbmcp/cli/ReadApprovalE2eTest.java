package com.kuraft.dbmcp.cli;

import static com.kuraft.dbmcp.cli.McpServer.arguments;
import static com.kuraft.dbmcp.core.config.Environment.DEVELOPMENT;
import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.McpServer.Reply;
import com.kuraft.dbmcp.cli.McpServer.Turn;
import com.kuraft.dbmcp.cli.UserHome.Login;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.sql.SqlKind;
import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Confirmation before reading, and "Allow for this session". */
class ReadApprovalE2eTest {
    private static final String TOOL = "execute_sql_query";
    private static final Map<String, Object> SELECT = arguments("connectionId", "dev-pg", "queryText", "SELECT 1");

    @TempDir Path dir;
    UserHome home;
    McpServer server;

    @BeforeEach void install() throws Exception { home = UserHome.installed(dir.resolve("home")); }

    @AfterEach void stop() { if (server != null) server.close(); }

    private void postgres(Permission read) throws Exception {
        Map<SqlKind, Permission> permissions = new EnumMap<>(UserHome.READ_ONLY);
        permissions.put(SqlKind.READ, read);
        home.connection("dev-pg", DEVELOPMENT, TestDb.PG, TestDb.PG.url(), new Login("ro", "ro-secret-pw"), null, permissions);
    }

    @Test void onceMeansOnce() throws Exception {
        postgres(Permission.ASK);
        server = new McpServer(home);
        server.reply = Reply.ONCE;
        server.ok(TOOL, SELECT);
        assertEquals(List.of("once", "deny"), McpServer.choices(server.forms.getLast()), "\"for this session\" is not offered if the conversation is not known");
        server.ok(TOOL, SELECT);
        assertEquals(2, server.forms.size());
        server.reply = Reply.CLOSE;
        server.fails("APPROVAL_DECLINED", TOOL, SELECT);
        assertEquals(3, server.forms.size());
    }

    @Test void sessionPermissionStaysInItsSession() throws Exception {
        postgres(Permission.ASK);
        server = new McpServer(home);
        server.reply = Reply.SESSION;
        server.ok(TOOL, SELECT, new Turn("t1", "S1"));
        assertEquals(List.of("once", "session", "deny"), McpServer.choices(server.forms.getLast()));
        server.ok(TOOL, SELECT, new Turn("t2", "S1"));
        assertEquals(1, server.forms.size(), "does not ask during the session");

        server.reply = Reply.DENY;
        server.fails("APPROVAL_DECLINED", TOOL, SELECT, new Turn("t3", null));
        assertEquals(2, server.forms.size(), "without a report from the hook, the permission is not used");
        server.fails("APPROVAL_DECLINED", TOOL, SELECT, new Turn("t4", "S2"));
        assertEquals(3, server.forms.size(), "in another conversation, the permission is not used");
        server.hook("end", "S1", null);
        server.fails("APPROVAL_DECLINED", TOOL, SELECT, new Turn("t5", "S1"));
        assertEquals(4, server.forms.size(), "the permission ends with the conversation");
    }

    /** In an app without hooks, "Allow for this session" does not appear even if the AI calls sync_session. */
    @Test void sessionPermissionNeedsAnAppThatNumbersItsCalls() throws Exception {
        postgres(Permission.ASK);
        server = new McpServer(home);
        server.reply = Reply.ONCE;
        server.hook("call", "S1", "x");
        server.ok(TOOL, SELECT);
        assertEquals(List.of("once", "deny"), McpServer.choices(server.forms.getLast()));
    }

    @Test void appsThatCannotAskNeverRunWhatNeedsConfirmation() throws Exception {
        postgres(Permission.ASK);
        server = new McpServer(home, false);
        assertTrue(server.fails("APPROVAL_UNAVAILABLE", TOOL, SELECT).contains("this app does not support confirmation forms"));
        server.close();
        server = new McpServer(home);
        server.reply = Reply.DECLINE;
        assertTrue(server.fails("APPROVAL_DECLINED", TOOL, SELECT).contains("the app declined without showing the confirmation form"));
    }

    /** The AI cannot pretend to be the hook to use the permission of another conversation. */
    @Test void aiCannotCallTheHookTool() throws Exception {
        server = new McpServer(home);
        server.fails("NOT_PERMITTED", "sync_session", arguments("event", "call", "claudeSessionId", "S1", "toolUseId", "x"), new Turn("toolu_ai", null));
    }

    /** Edited settings cannot be used until a person approves them in a terminal. The server can keep running. */
    @Test void editedSettingsStopTheConnectionUntilApproved() throws Exception {
        postgres(Permission.ALLOW);
        server = new McpServer(home);
        server.ok(TOOL, SELECT);
        Path file = home.connectionFile("dev-pg");
        Files.writeString(file, Files.readString(file).replace("\nread = \"allow\"", "\nread = \"ask\""));
        server.fails("CONFIG_CHANGED", TOOL, SELECT);
        try (Tty t = home.dbmcp("connection", "review", "dev-pg")) {
            t.answer("Approve these settings\\?.*: ", "y");
            t.finish(0);
        }
        assertEquals(0, server.forms.size());
        server.reply = Reply.ONCE;
        server.ok(TOOL, SELECT);
        assertEquals(1, server.forms.size());
    }

    @Test void administratorAccountAsksBeforeReading() throws Exception {
        home.connection("dev-h2sa", DEVELOPMENT, TestDb.H2, UserHome.h2(dir.resolve("h2db")), new Login("sa", "admin-pw"), null, UserHome.READ_ONLY);
        server = new McpServer(home);
        server.fails("APPROVAL_DECLINED", TOOL, arguments("connectionId", "dev-h2sa", "queryText", "SELECT 1"));
        assertEquals(1, server.forms.size());
    }
}
