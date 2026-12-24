package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.wire.Frames;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** From installation to the end of use. Sets everything up from the screen alone, and starts the server the way it was registered with Claude Code. */
class ServeE2eTest {
    @TempDir Path dir;

    @Test void fromSetupToExit() throws Exception {
        UserHome home = UserHome.installed(dir.resolve("home"));
        Path db = dir.resolve("app.db");
        UserHome.sqliteOrders(db);
        try (Tty t = home.dbmcp("connection", "add")) {
            t.answer("Name \\(.*: ", "dev-sqlite");
            t.answer("Number: ", "1");
            t.choose("SQLite \\(will be downloaded\\)");
            t.answer("download and register it\\?.*: ", "y");
            t.answer("Location of the database file.*: ", db.toString());
            t.answer("Number \\[1\\]: ", "");
            t.answer("Register this connection\\?.*: ", "y");
            t.expect("The connection is ready to use");
            t.finish(0);
        }

        Map<?, ?> server = (Map<?, ?>) ((Map<?, ?>) UserHome.json(Files.readString(home.root.resolve(".claude.json"))).get("mcpServers")).get("db-mcp");
        List<String> command = Stream.concat(Stream.of(server.get("command")), ((List<?>) server.get("args")).stream()).map(Object::toString).toList();
        Process p = home.start(new ProcessBuilder(command).redirectError(dir.resolve("serve.err").toFile()));
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)); OutputStream out = p.getOutputStream()) {
            send(out, Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params",
                    Map.of("protocolVersion", "2025-11-25", "capabilities", Map.of(), "clientInfo", Map.of("name", "e2e", "version", "1"))));
            assertEquals("2025-11-25", ((Map<?, ?>) UserHome.json(in.readLine()).get("result")).get("protocolVersion"));
            send(out, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
            send(out, Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call", "params",
                    Map.of("name", "execute_sql_query", "arguments", Map.of("connectionId", "dev-sqlite", "queryText", "SELECT memo FROM orders WHERE id = 1"))));
            String reply = in.readLine();
            assertTrue(reply.contains("メモ1"), reply);

            List<ProcessHandle> workers = p.descendants().toList();
            assertFalse(workers.isEmpty(), "the driver process is running");
            out.close();
            assertTrue(p.waitFor(10, TimeUnit.SECONDS), "ends when standard input is closed");
            assertEquals(0, p.exitValue());
            for (ProcessHandle w : workers) Await.until("the driver process is gone", () -> !w.isAlive());
        } finally {
            p.destroyForcibly();
        }
        String log = home.withoutTerminal("log", "--connection", "dev-sqlite").out();
        assertTrue(log.contains("SELECT memo FROM orders") && !log.contains("before its end was recorded"), log);
    }

    private static void send(OutputStream out, Map<String, Object> message) throws Exception {
        out.write((Frames.JSON.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
