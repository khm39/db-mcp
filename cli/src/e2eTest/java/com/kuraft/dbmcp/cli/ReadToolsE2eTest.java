package com.kuraft.dbmcp.cli;

import static com.kuraft.dbmcp.cli.McpServer.arguments;
import static com.kuraft.dbmcp.cli.McpServer.rows;
import static com.kuraft.dbmcp.core.config.Environment.DEVELOPMENT;
import static com.kuraft.dbmcp.core.config.Environment.PRODUCTION;
import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.McpServer.Running;
import com.kuraft.dbmcp.cli.UserHome.Login;
import com.kuraft.dbmcp.core.worker.TestDb;
import com.kuraft.dbmcp.wire.Frames;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The tools that do not change a database. No test changes the databases or settings, so they share one server. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
class ReadToolsE2eTest {
    private static final Login RO = new Login("ro", "ro-secret-pw"), RW = new Login("rw", "rw-secret-pw"),
            READER = new Login("reader", "reader-pw"), SA = new Login("sa", "admin-pw"), NOBODY = new Login("", null);

    UserHome home;
    McpServer server;

    @BeforeAll void start(@TempDir Path dir) throws Exception {
        home = UserHome.installed(dir.resolve("home"));
        UserHome.sqliteOrders(dir.resolve("app.db"));
        String h2 = UserHome.h2(dir.resolve("h2db"));
        home.connection("dev-pg", DEVELOPMENT, TestDb.PG, TestDb.PG.url(), RO, RW, UserHome.CAREFULLY);
        home.connection("dev-my", DEVELOPMENT, TestDb.MY, TestDb.MY.url(), RO, null, UserHome.READ_ONLY);
        home.connection("dev-sqlite", DEVELOPMENT, TestDb.SQLITE, "jdbc:sqlite:" + dir.resolve("app.db"), NOBODY, NOBODY, UserHome.FREELY);
        home.connection("dev-h2", DEVELOPMENT, TestDb.H2, h2, READER, SA, UserHome.FREELY);
        home.h2Server("dev-h2server", dir.resolve("h2server"), READER, SA, UserHome.FREELY);
        home.connection("dev-h2sa", DEVELOPMENT, TestDb.H2, h2, SA, null, UserHome.READ_ONLY);
        home.connection("prod", PRODUCTION, TestDb.PG, TestDb.PG.url(), RO, null, UserHome.READ_ONLY);
        server = new McpServer(home);
    }

    @AfterAll void stop() { if (server != null) server.close(); }

    @AfterEach void nobodyWasAsked() {
        int asked = server.forms.size();
        server.forms.clear();
        assertEquals(0, asked, "no form appears on connections that allow reading without confirmation");
    }

    @Test void toolsDescribeThemselves() {
        assertEquals("db-mcp", server.client.getServerInfo().name());
        List<Tool> tools = server.client.listTools().tools();
        assertEquals(15, tools.size());
        for (Tool t : tools) {
            if (t.name().equals("sync_session")) continue; // Only for hooks
            assertEquals(!t.name().endsWith("_change"), t.annotations().readOnlyHint(), t.name());
            assertEquals(t.name().equals("execute_sql_change"), t.annotations().destructiveHint(), t.name());
            assertTrue(t.description().length() > 60, t.name());
            assertTrue(("mcp__db-mcp__" + t.name()).length() <= 128, t.name());
        }
    }

    @Test void connectionsHideWhereAndWho() {
        Map<String, Object> r = server.ok("list_database_connections", Map.of());
        List<?> all = (List<?>) r.get("connections");
        Set<Object> names = new HashSet<>(), writable = new HashSet<>();
        for (Object o : all) {
            Map<?, ?> c = (Map<?, ?>) o;
            names.add(c.get("connectionId"));
            if (Boolean.TRUE.equals(c.get("canWrite"))) writable.add(c.get("connectionId"));
            assertEquals(true, c.get("usable"), c.toString());
        }
        assertEquals(Set.of("dev-pg", "dev-my", "dev-sqlite", "dev-h2", "dev-h2server", "dev-h2sa", "prod"), names);
        assertEquals(Set.of("dev-pg", "dev-sqlite", "dev-h2", "dev-h2server"), writable);
        String text = Frames.JSON.writeValueAsString(r);
        assertFalse(text.contains("jdbc:") || text.contains("\"ro\""), text);
    }

    @ParameterizedTest
    @CsvSource({"dev-pg, public, orders", "dev-my, shop, orders", "dev-sqlite, main, orders", "dev-h2, PUBLIC, T", "dev-h2server, PUBLIC, T"})
    void everyDatabaseCanBeExploredAndRead(String name, String schema, String table) {
        Map<String, Object> connection = arguments("connectionId", name);
        Map<String, Object> tested = server.ok("test_database_connection", connection);
        assertEquals(true, tested.get("connected"), tested.toString());
        assertEquals("verified", tested.get("readAccount"), tested.toString());
        assertFalse(((List<?>) server.ok("list_database_schemas", connection).get("schemas")).isEmpty());
        Object kinds = server.ok("list_schema_object_kinds", connection).get("kinds");
        assertTrue(kinds.toString().contains("VIEW"), kinds.toString());
        List<?> objects = (List<?>) server.ok("list_schema_objects", arguments("connectionId", name, "schemaName", schema)).get("objects");
        assertTrue(objects.stream().anyMatch(o -> table.equals(((Map<?, ?>) o).get("name"))), objects.toString());
        Map<String, Object> described = server.ok("get_database_object_description",
                arguments("connectionId", name, "objectName", table.toLowerCase(Locale.ROOT), "schemaName", schema));
        assertNotNull(described.get("primaryKey"), described.toString());
        assertFalse(described.containsKey("unavailable"), described.toString());
        assertEquals(1, rows(server.ok("preview_table_data", arguments("connectionId", name, "tableName", table, "maxRowCount", 1))).size());
        assertFalse(((List<?>) server.ok("search_database_objects", arguments("connectionId", name, "namePattern", "id", "kind", "COLUMN")).get("objects")).isEmpty());

        Object count = ((List<?>) rows(server.ok("execute_sql_query", arguments("connectionId", name,
                "queryText", "SELECT count(*) FROM " + table + " WHERE id > ?", "queryParameters", List.of(0)))).getFirst()).getFirst();
        assertTrue(Long.parseLong(count.toString()) >= 1, count.toString());
        server.fails("NOT_A_READ", "execute_sql_query", arguments("connectionId", name, "queryText", "DELETE FROM " + table + " WHERE id = 1"));
        server.fails("MULTIPLE_STATEMENTS", "execute_sql_query", arguments("connectionId", name, "queryText", "SELECT 1; DELETE FROM " + table));
    }

    @Test void longResultsContinue() {
        Map<String, Object> r = server.ok("execute_sql_query", arguments("connectionId", "dev-sqlite", "queryText", "SELECT id FROM orders ORDER BY id", "maxRowCount", 10));
        assertEquals("maxRowCount", r.get("truncatedBy"));
        Map<String, Object> next = server.ok("fetch_query_result", arguments("resultSetId", r.get("resultSetId"), "offset", r.get("nextOffset")));
        assertEquals(List.of(11), rows(next).getFirst());
        server.fails("RESULT_EXPIRED", "fetch_query_result", arguments("resultSetId", "r-999", "offset", 0));
    }

    @Test void severalTablesAreDescribedInOneCall() {
        List<?> all = (List<?>) server.ok("get_database_object_description", arguments("connectionId", "dev-pg", "objectNames", List.of("public.orders", "parcels"))).get("descriptions");
        assertEquals(List.of("orders", "parcels"), all.stream().map(d -> (Object) ((Map<?, ?>) d).get("name")).toList());
        server.fails("INVALID_ARGUMENT", "get_database_object_description", arguments("connectionId", "dev-pg"));
        server.fails("INVALID_ARGUMENT", "get_database_object_description", arguments("connectionId", "dev-pg", "objectName", "orders", "objectNames", List.of("parcels")));
    }

    @Test void mistakesAreExplained() {
        server.fails("UNCLASSIFIED", "execute_sql_query", arguments("connectionId", "dev-sqlite", "queryText", "PRAGMA table_info(orders)"));
        assertFalse(rows(server.query("dev-sqlite", "SELECT * FROM pragma_table_info('orders')")).isEmpty());
        server.fails("SQL_ERROR", "execute_sql_query", arguments("connectionId", "dev-sqlite", "queryText", "SELECT nope FROM orders"));
        server.fails("SQL_ERROR", "execute_sql_query", arguments("connectionId", "dev-pg", "queryText", "SELECT nope FROM orders"));
        server.fails("UNCLASSIFIED", "execute_sql_query", arguments("connectionId", "dev-h2sa", "queryText", "SELECT FILE_WRITE('a', '/tmp/x')"));
        server.fails("INVALID_ARGUMENT", "execute_sql_query", arguments("connectionId", "dev-pg", "sql", "SELECT 1"));
    }

    @Test void aiCanStopARunningQuery() throws Exception {
        Running slow = server.start("execute_sql_query", arguments("connectionId", "dev-pg", "queryText", "SELECT pg_sleep(60)"));
        Await.until("the SQL starts", () -> !server.runningQueries("dev-pg").isEmpty());
        Object id = server.runningQueries("dev-pg").getFirst().get("sessionId");
        assertEquals(true, server.ok("cancel_sql_query", arguments("sessionId", id)).get("stopped"));
        assertTrue(slow.text().startsWith("CANCELLED"), slow.text());
    }

    /** Pressing Esc stops it at once without a reply. */
    @Test void escapeStopsARunningQuery() throws Exception {
        int before = home.log("dev-pg").size();
        Running slow = server.start("execute_sql_query", arguments("connectionId", "dev-pg", "queryText", "SELECT pg_sleep(60)"));
        Await.until("the SQL starts", () -> !server.runningQueries("dev-pg").isEmpty());
        slow.cancel();
        Await.until("the stop is recorded", () -> home.log("dev-pg").stream().skip(before).anyMatch(r -> r.get("sql") != null && r.get("sql").toString().contains("pg_sleep")));
        Map<String, Object> r = home.log("dev-pg").stream().skip(before).filter(x -> x.get("sql") != null && x.get("sql").toString().contains("pg_sleep")).findFirst().orElseThrow();
        assertEquals("CANCELLED", r.get("error"), r.toString());
        assertEquals(true, r.get("cancelRequested"), r.toString());
        server.query("dev-pg", "SELECT 1");
        assertFalse(slow.answered(), "an interrupted request gets no reply");
    }
}
