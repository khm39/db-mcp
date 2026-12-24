package com.kuraft.dbmcp.core.worker;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.Cancellation;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class WorkerProcessTest {
    static final Duration T = Duration.ofSeconds(20);

    static Map<String, Object> query(String sql, Object... parameters) {
        Map<String, Object> m = new HashMap<>(Map.of("type", "query", "sql", sql, "maxRows", 1000, "maxBytes", 4_000_000, "maxValueChars", 10_000));
        m.put("parameters", new ArrayList<>(java.util.Arrays.asList(parameters)));
        return m;
    }

    static List<?> rows(Map<String, Object> r) { return (List<?>) r.get("rows"); }

    static DbmcpException fails(WorkerProcess w, Map<String, Object> request) {
        return assertThrows(DbmcpException.class, () -> w.call(request, T));
    }

    static Map<String, Object> meta(String what, String... kv) {
        Map<String, Object> m = new HashMap<>(Map.of("type", "metadata", "what", what));
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @ParameterizedTest
    @EnumSource(names = {"PG", "MY"})
    void readsAndRefusesWrites(TestDb db) throws Exception {
        try (WorkerProcess w = db.start("rw")) { // Even for an account that can write, the read-only transaction stops it
            assertEquals("[[1, customer 1]]", rows(w.call(query("SELECT id, name FROM customers WHERE id = ?", 1), T)).toString());
            Map<String, Object> many = w.call(query("SELECT id FROM orders"), T);
            assertEquals(1000, rows(many).size());
            assertEquals("rows", many.get("truncatedBy"));
            for (String sql : List.of("INSERT INTO customers VALUES (100000, 'x', 'x')", "UPDATE orders SET status = 'x'", "DELETE FROM orders",
                    "CREATE TABLE z (id int)", "DROP TABLE orders", "SELECT sneaky_write()")) {
                DbmcpException e = fails(w, query(sql));
                assertEquals(ErrorCode.SQL_ERROR, e.code, sql);
                // The MySQL driver sometimes refuses by itself before sending anything to the database
                assertTrue(List.of("25006", "S1009").contains(e.sqlState), sql + ": " + e.sqlState + e.getMessage());
            }
            assertEquals("[[5000]]", rows(w.call(query("SELECT count(*) FROM orders"), T)).toString());
        }
    }

    @Test void postgresValues() throws Exception {
        try (WorkerProcess w = TestDb.PG.start("ro")) {
            List<?> r = rows(w.call(query("SELECT * FROM types_t ORDER BY i8 DESC"), T));
            assertEquals("[true, 9223372036854775807, 12345678901234567890.123, 0.1, 0.1, 日本語 😀, {type=binary, bytes=2}, {\"a\": 1}, "
                    + "11111111-2222-3333-4444-555555555555, 2026-12-24, 2026-12-24 01:02:03.456, 2026-12-23 16:02:03+00, {1,2}, 1010, $1,234.50]", r.get(0).toString());
            assertInstanceOf(String.class, ((List<?>) r.get(0)).get(1));
            assertEquals("[null, 1, 10.50, NaN, null, , null, null, null, null, null, null, null, null, null]", r.get(1).toString());
            assertEquals("[[1]]", rows(w.call(query("SELECT count(*) FROM types_t WHERE d = ? AND u = ? AND ts < ? AND tz > ?", "2026-12-24",
                    Map.of("type", "uuid", "value", "11111111-2222-3333-4444-555555555555"),
                    Map.of("type", "timestamp", "value", "2027-01-01T00:00:00"),
                    Map.of("type", "timestamptz", "value", "2026-01-01T00:00:00Z")), T)).toString());
            assertEquals("[[1]]", rows(w.call(query("SELECT count(*) FROM types_t WHERE j ?? 'a'"), T)).toString());
            Map<String, Object> warned = w.call(query("SELECT warn_me()"), T);
            assertEquals(List.of("注意してください"), warned.get("warnings"));
            Map<String, Object> cut = new HashMap<>(query("SELECT repeat('あ', 50)"));
            cut.put("maxValueChars", 10);
            assertEquals("[[{type=cut, text=ああああああああああ, chars=50}]]", rows(w.call(cut, T)).toString());
        }
    }

    @Test void mysqlValues() throws Exception {
        try (WorkerProcess w = TestDb.MY.start("ro")) {
            List<?> r = rows(w.call(query("SELECT * FROM types_t ORDER BY i8 DESC"), T));
            assertEquals("[2, 18446744073709551615, 12345678901234567890.123, 0.1, 日本語 😀, {type=binary, bytes=2}, {\"a\": 1}, "
                    + "2026-12-24, 2026-12-24 01:02:03.456, b'1010', 2026]", r.get(0).toString());
            assertEquals("[null, 1, 10.500, null, , null, null, null, null, null, null]", r.get(1).toString());
            assertEquals("[[1]]", rows(w.call(query("SELECT count(*) FROM types_t WHERE d = ? AND ts < ?", "2026-12-24",
                    Map.of("type", "timestamp", "value", "2027-01-01T00:00:00")), T)).toString());
            assertFalse(((List<?>) w.call(query("SELECT CAST('abc' AS SIGNED)"), T).get("warnings")).isEmpty());
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"PG", "MY"})
    void prepareFindsMistakesWithoutExecuting(TestDb db) throws Exception {
        try (WorkerProcess w = db.start("rw")) {
            assertEquals(2, w.call(Map.of("type", "prepare", "sql", "SELECT id, name FROM customers WHERE id = ?"), T).get("columnCount"));
            assertEquals(ErrorCode.SQL_ERROR, fails(w, Map.of("type", "prepare", "sql", "SELECT no_such FROM customers")).code);
            long start = System.nanoTime();
            w.call(Map.of("type", "prepare", "sql", db == TestDb.PG ? "SELECT pg_sleep(3)" : "SELECT SLEEP(3)"), T);
            assertTrue(System.nanoTime() - start < 2_000_000_000L, "it should only be prepared, but it ran");
            // In a read-only transaction, MySQL refuses even to prepare a write
            if (db == TestDb.PG) w.call(Map.of("type", "prepare", "sql", "UPDATE orders SET status = 'x'"), T);
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"PG", "MY"})
    void cancelsAndTimesOut(TestDb db) throws Exception {
        String sleep = db == TestDb.PG ? "SELECT pg_sleep(20)" : "SELECT SLEEP(20) FROM customers";
        try (WorkerProcess w = db.start("ro")) {
            long start = System.nanoTime();
            assertEquals(ErrorCode.TIMEOUT, assertThrows(DbmcpException.class, () -> w.call(query(sleep), Duration.ofSeconds(1))).code);
            assertTrue(System.nanoTime() - start < 5_000_000_000L);
            assertTrue(w.isAlive(), "it stops when cancelled, and the process stays alive");
            Cancellation stop = new Cancellation();
            Runnable stopSoon = () -> CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS).execute(stop::cancel);
            assertEquals(ErrorCode.CANCELLED, assertThrows(DbmcpException.class, () -> w.call(query(sleep), T, stop, stopSoon)).code);
            assertEquals(ErrorCode.CANCELLED, assertThrows(DbmcpException.class, () -> w.call(query("SELECT 1"), T, stop, () -> fail("nothing is sent after the stop"))).code);
            // While another request runs, it waits for its turn, and is refused after the limit (2 seconds in this test)
            Cancellation other = new Cancellation();
            CountDownLatch sent = new CountDownLatch(1);
            Thread t = Thread.ofVirtual().start(() -> assertThrows(DbmcpException.class, () -> w.call(query(sleep), T, other, sent::countDown)));
            sent.await();
            assertEquals(ErrorCode.BUSY, fails(w, query("SELECT 1")).code);
            other.cancel();
            t.join();
            assertEquals("[[1]]", rows(w.call(query("SELECT 1"), T)).toString());
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"PG", "MY"})
    void describes(TestDb db) throws Exception {
        try (WorkerProcess w = db.start("rw")) { // On MySQL, functions that the account may not run are not visible
            String s = db == TestDb.PG ? "public" : "shop";
            assertTrue(w.call(meta("schemas"), T).toString().contains(db == TestDb.PG
                    ? "{databaseName=shop, schemaName=public, isDefault=true}" : "{databaseName=shop, schemaName=null, isDefault=true}"));
            assertTrue(((List<?>) w.call(meta("kinds"), T).get("kinds")).containsAll(List.of("TABLE", "VIEW", "FUNCTION", "PROCEDURE")));
            String objects = w.call(meta("objects", "schemaName", s), T).get("objects").toString();
            assertTrue(objects.contains("kind=TABLE, name=customers, comment=顧客"), objects);
            assertTrue(objects.contains("kind=VIEW, name=paid_orders"), objects);
            assertTrue(objects.contains("kind=PROCEDURE, name=close_orders"), objects);
            Map<String, Object> orders = w.call(meta("describe", "schemaName", s, "objectName", "ORDERS"), T);
            assertEquals(List.of("id"), orders.get("primaryKey"));
            assertNull(orders.get("unavailable"));
            assertTrue(orders.get("columns").toString().contains("comment=状態"), orders.toString());
            assertTrue(orders.get("foreignKeys").toString().contains("columns=[customer_id], table=" + s + ".customers, tableColumns=[id]"), orders.toString());
            assertTrue(orders.get("indexes").toString().contains("name=orders_status_idx, unique=false, columns=[status, created_at]"), orders.toString());
            Map<String, Object> customers = w.call(meta("describe", "objectName", "customers"), T);
            assertTrue(customers.get("referencedBy").toString().contains("columns=[id], table=" + s + ".orders, tableColumns=[customer_id]"), customers.toString());
            String fn = w.call(meta("describe", "kind", "function", "objectName", "add_tax", "schemaName", s), T).toString();
            assertTrue(fn.contains("name=rate") && fn.contains(db == TestDb.PG ? "returns=int4" : "returns=DECIMAL"), fn);
            String proc = w.call(meta("describe", "kind", "PROCEDURE", "objectName", "close_orders", "schemaName", s), T).toString();
            assertTrue(proc.contains("direction=in"), proc);
            String found = w.call(meta("search", "namePattern", "STATUS"), T).toString();
            assertTrue(found.contains("kind=COLUMN, table=orders, name=status"), found);
            assertFalse(found.contains("pg_catalog") || found.contains("performance_schema"), found);
            Map<String, Object> odd = w.call(meta("locate", "objectName", db == TestDb.PG ? "odd \"name" : "odd `name"), T);
            assertEquals(db == TestDb.PG ? "Odd \"Name" : "Odd `Name", odd.get("name"));
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"PG", "MY"})
    void describesAcceptedValuesAndViews(TestDb db) throws Exception {
        try (WorkerProcess w = db.start("ro")) {
            Map<String, Object> parcels = w.call(meta("describe", "objectName", "parcels"), T);
            assertNull(parcels.get("unavailable"), parcels.toString());
            assertEquals(List.of("packed", "in transit", "customer's"), ((Map<?, ?>) parcels.get("allowedValues")).get("st"));
            assertTrue(parcels.get("checkConstraints").toString().matches("(?s).*name=parcels_sz_ck, definition=.*'?S.*L.*"), parcels.toString());
            assertFalse(parcels.containsKey("definition"), "a table has no SQL to show");
            if (db == TestDb.PG) {
                assertEquals(List.of("packed", "in transit", "customer's"), ((Map<?, ?>) parcels.get("allowedValues")).get("seen"), "the values of an array");
                assertTrue(parcels.get("checkConstraints").toString().contains("column=id, definition=CHECK (VALUE > 0)"), parcels.toString());
            }
            Map<String, Object> view = w.call(meta("describe", "objectName", "paid_orders"), T);
            assertTrue(view.get("definition").toString().contains("'paid'"), view.toString());
            assertNull(view.get("unavailable"), view.toString());
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"PG", "MY"})
    void describesSeveralAtOnce(TestDb db) throws Exception {
        try (WorkerProcess w = db.start("ro")) {
            Map<String, Object> request = meta("describe");
            request.put("objectNames", List.of("orders", (db == TestDb.PG ? "public" : "shop") + ".customers", "nothing", "nowhere.orders"));
            List<?> all = (List<?>) w.call(request, T).get("descriptions");
            assertEquals(List.of("orders", "customers", "nothing", "nowhere.orders"), all.stream().map(d -> (Object) ((Map<?, ?>) d).get("name")).toList());
            assertNotNull(((Map<?, ?>) all.get(1)).get("columns"));
            assertTrue(((Map<?, ?>) all.get(2)).get("error").toString().contains("Not found"), all.toString());
            assertTrue(((Map<?, ?>) all.get(3)).get("error").toString().contains("Not found"), all.toString());
            String schema = db == TestDb.PG ? "public" : "shop";
            request.put("schemaName", schema);
            request.put("objectNames", List.of(schema + ".customers", schema + ".dot.ted", "nowhere.orders"));
            all = (List<?>) w.call(request, T).get("descriptions");
            assertNotNull(((Map<?, ?>) all.get(0)).get("columns"), "the schema can be given twice: " + all);
            assertEquals("dot.ted", ((Map<?, ?>) all.get(1)).get("name"), all.toString());
            assertTrue(((Map<?, ?>) all.get(2)).get("error").toString().contains("Not found"), all.toString());
            if (db == TestDb.MY) assertEquals(List.of("a\\b", "c\nd"), ((Map<?, ?>) w.call(meta("describe", "objectName", "dot.ted"), T).get("allowedValues")).get("e"));
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"PG", "MY"})
    void searchesComments(TestDb db) throws Exception {
        try (WorkerProcess w = db.start("ro")) {
            assertEquals(List.of("sz"), found(w, "how big"));
            assertEquals(List.of("parcels"), found(w, "BOXES"), "ignores case");
            assertEquals(List.of("parcels"), found(w, "parcel way"), "one word in the name, one in the comment");
            assertEquals(List.of("parcels"), found(w, "*boxes*"));
            assertEquals(List.of("parcels"), found(w, "parcel*"));
            assertEquals(List.of("sz"), found(w, "bi*"), "a pattern can match one word of a comment");
            assertEquals(List.of(), found(w, "ig*"), "but not a part of it");
            List<Object> customer = found(w, "customer");
            assertEquals("parcels", customer.getLast(), "matches in the name come first: " + customer);
            assertTrue(customer.containsAll(List.of("customers", "customer_id")), customer.toString());
        }
    }

    private static List<Object> found(WorkerProcess w, String text) throws Exception {
        return ((List<?>) w.call(meta("search", "namePattern", text), T).get("objects")).stream().map(o -> (Object) ((Map<?, ?>) o).get("name")).toList();
    }

    @Test void h2DescribesAcceptedValuesAndViews(@TempDir Path dir) throws Exception {
        String url = "jdbc:h2:" + dir.resolve("app").toUri().getPath();
        TestDb.H2.run(url, "sa", "", "create domain natural_number as int check (value >= 0)", "create domain positive as natural_number check (value > 0)",
                "create table parcels(id positive primary key, st enum('packed', 'in transit'), seen enum('a', 'b') array, sz char(1), constraint sz_ck check (sz in ('S', 'L')))",
                "create view small as select id from parcels where sz = 'S'", "comment on table parcels is 'Boxes'", "create user reader password 'r'", "grant select on schema public to reader");
        try (WorkerProcess w = TestDb.H2.start(url, "reader", "r")) {
            Map<String, Object> parcels = w.call(meta("describe", "objectName", "parcels"), T);
            assertNull(parcels.get("unavailable"), parcels.toString());
            assertEquals("{ST=[packed, in transit], SEEN=[a, b]}", parcels.get("allowedValues").toString());
            String checks = parcels.get("checkConstraints").toString();
            assertTrue(checks.contains("name=SZ_CK, definition=") && checks.contains("column=ID, definition=VALUE > 0") && checks.contains("column=ID, definition=VALUE >= 0"), checks);
            assertTrue(w.call(meta("describe", "objectName", "small"), T).get("definition").toString().contains("'S'"));
            assertEquals(List.of("PARCELS"), found(w, "boxes"));
        }
    }

    @Test void checksPostgresAccounts() throws Exception {
        for (var x : Map.of("ro", true, "rw", false, "sneaky", false, "colw", false, "allw", false).entrySet()) {
            try (WorkerProcess w = TestDb.PG.start(x.getKey())) {
                Map<String, Object> r = w.call(Map.of("type", "check"), T);
                assertEquals(x.getValue(), r.get("accountReadOnly"), x.getKey() + r);
                assertEquals("lower", r.get("unquotedIdentifiers"));
                assertEquals("verified", r.get("readOnlyTransaction"));
            }
        }
    }

    @Test void checksMysqlAccounts() throws Exception {
        for (var x : Map.of("ro", true, "rw", false, "rolero", true, "rolerw", false, "colw", false).entrySet()) {
            try (WorkerProcess w = TestDb.MY.start(x.getKey())) {
                Map<String, Object> r = w.call(Map.of("type", "check"), T);
                assertEquals(x.getValue(), r.get("accountReadOnly"), x.getKey() + r);
                assertEquals("`", r.get("identifierQuote"));
            }
        }
    }

    @Test void h2WriteTest(@TempDir Path dir) throws Exception {
        String url = "jdbc:h2:" + dir.resolve("t").toUri().getPath() + ";AUTO_SERVER=TRUE";
        TestDb.H2.run(url, "sa", "pw", "SELECT 1");
        try (WorkerProcess admin = TestDb.H2.start(url, "sa", "pw")) {
            for (String step : List.of("create", "visible", "rollback", "prepare")) {
                Map<String, Object> r = admin.call(Map.of("type", "writeTest", "step", step, "table", "db_mcp_test_abcd1234"), T);
                assertEquals(1, r.get("rows"), step);
                if (step.equals("prepare")) assertNotNull(r.get("badColumn"));
            }
            Map<String, Object> refused = admin.call(Map.of("type", "writeTest", "step", "refused", "table", "db_mcp_test_abcd1234"), T);
            assertNull(refused.get("insert"), "it succeeds because this is an administrator");
            admin.call(Map.of("type", "writeTest", "step", "drop", "table", "db_mcp_test_abcd1234"), T);
            assertEquals(ErrorCode.DRIVER_FAILED, fails(admin, Map.of("type", "writeTest", "step", "drop", "table", "orders")).code);
            assertEquals("[[1]]", rows(admin.call(query("SELECT 1"), T)).toString());
            assertEquals(false, admin.call(Map.of("type", "check"), T).get("accountReadOnly"));
            assertTrue(((List<?>) admin.call(meta("objects", "schemaName", "INFORMATION_SCHEMA", "kind", "VIEW"), T).get("objects")).size() > 5);
        }
    }

    @Test void h2OwnFileIsOpenedReadOnly(@TempDir Path dir) throws Exception {
        String url = "jdbc:h2:" + dir.resolve("app").toUri().getPath();
        TestDb.H2.run(url, "sa", "", "create table t(id int primary key)", "insert into t values(1)", "create user reader password 'r'",
                "grant select, insert on schema public to reader");
        byte[] before = Files.readAllBytes(dir.resolve("app.mv.db"));
        try (WorkerProcess w = TestDb.H2.start(url, "reader", "r")) {
            Map<String, Object> r = w.call(Map.of("type", "check"), T);
            assertEquals(true, r.get("accountReadOnly"), r.toString());
            assertEquals("verified", r.get("readOnlyTransaction"));
            assertEquals("[[1]]", rows(w.call(query("SELECT * FROM t"), T)).toString());
            assertEquals("90097", fails(w, query("INSERT INTO t VALUES (2)")).sqlState);
        }
        try (var other = TestDb.H2.connect(url + "2", "sa", ""); WorkerProcess w = TestDb.H2.start(url + "2", "sa", "")) {
            assertTrue(fails(w, query("SELECT 1")).getMessage().contains("AUTO_SERVER"));
        }
        Files.delete(dir.resolve("app2.mv.db"));
        Path left = Files.createDirectories(TestDb.work().resolve("999999999-left"));
        try (WorkerProcess w = TestDb.H2.start(url, "sa", "")) {
            assertFalse(Files.exists(left), "deletes what a DB MCP that has already ended left behind");
            assertEquals(false, w.call(Map.of("type", "check"), T).get("accountReadOnly"));
            assertEquals("90097", fails(w, query("INSERT INTO t VALUES (2)")).sqlState);
        }
        assertArrayEquals(before, Files.readAllBytes(dir.resolve("app.mv.db")), "reading alone does not change the file");
        for (String bad : List.of(url + "x", url + ";ACCESS_MODE_DATA=rw", "jdbc:h2:mem:a"))
            assertEquals(ErrorCode.CONNECTION_FAILED, failsToStartOrRead(TestDb.H2, bad), bad);
        try (var s = Files.list(dir)) {
            assertEquals(List.of("app.mv.db"), s.map(p -> p.getFileName().toString()).toList(), "creates no other files");
        }
    }

    private static ErrorCode failsToStartOrRead(TestDb db, String url) throws Exception {
        try (WorkerProcess w = db.start(url, "sa", "")) {
            return fails(w, query("SELECT 1")).code;
        } catch (DbmcpException e) {
            return e.code;
        }
    }

    @Test void sqlite(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("日本 語.db");
        String url = "jdbc:sqlite:" + file;
        TestDb.SQLITE.run(url, "", "", "create table t(id integer primary key, name text not null, d date, amount decimal(10,2), b blob, flag boolean)",
                "insert into t values(1,'007','2026-01-02',1.5,x'00ff',1),(2,'日本','xx','zz',null,0),(9007199254740993,'big',null,10,'文字',null)",
                "create table \"注文 表\"(id int, t_id int references t(id))", "create index ix on \"注文 表\"(t_id)", "create view v as select id from t",
                "create virtual table memo using fts5(body)");
        byte[] before = Files.readAllBytes(file);
        try (WorkerProcess w = TestDb.SQLITE.start(url, "", "")) {
            Map<String, Object> r = w.call(Map.of("type", "check"), T);
            assertEquals(true, r.get("accountReadOnly"), r.toString());
            assertEquals("verified", r.get("readOnlyTransaction"));
            assertEquals("[[1, 007, 2026-01-02, 1.5, {type=binary, bytes=2}, 1], [2, 日本, xx, zz, null, 0], [9007199254740993, big, null, 10, 文字, null]]",
                    rows(w.call(query("SELECT * FROM t ORDER BY id"), T)).toString());
            // The type of a column with an expression is not fixed. It does not depend on the row before, and a leading 0 in a string is kept
            assertEquals("[[1], [007], [null]]", rows(w.call(query("SELECT 1 UNION ALL SELECT '007' UNION ALL SELECT NULL"), T)).toString());
            assertEquals("[[1]]", rows(w.call(query("SELECT id FROM t WHERE amount + 0 > ? AND name = ?", new java.math.BigDecimal("1.25"), "007"), T)).toString());
            for (String sql : List.of("INSERT INTO t(id,name) VALUES (9,'x')", "CREATE TABLE z(a)", "CREATE TEMP TABLE z(a)", "PRAGMA user_version = 5",
                    "ATTACH '" + dir.resolve("new.db") + "' AS n", "DROP TABLE t"))
                fails(w, query(sql));
            assertEquals("[{databaseName=null, schemaName=main, isDefault=true}]", w.call(meta("schemas"), T).get("schemas").toString());
            for (String schema : new String[] {null, "main"}) {
                var m = schema == null ? meta("objects") : meta("objects", "schemaName", schema);
                String all = w.call(m, T).get("objects").toString();
                assertTrue(all.contains("name=t}") && all.contains("name=注文 表}") && all.contains("kind=VIEW") && all.contains("name=memo}") && !all.contains("sqlite_"), all);
            }
            String described = w.call(meta("describe", "schemaName", "main", "objectName", "注文 表"), T).toString();
            assertTrue(described.contains("table=t, tableColumns=[id]") && described.contains("name=ix"), described);
            Map<String, Object> t = w.call(meta("describe", "objectName", "t"), T);
            assertTrue(t.toString().contains("table=注文 表"), t.toString());
            assertTrue(t.get("definition").toString().startsWith("CREATE TABLE t(") && !t.containsKey("checkConstraints") && !t.containsKey("unavailable"), t.toString());
            assertEquals("CREATE VIEW v as select id from t", w.call(meta("describe", "objectName", "v"), T).get("definition"));
            assertFalse(w.call(meta("search", "namePattern", "name"), T).toString().contains("sqlite_"));
            assertTrue(fails(w, meta("objects", "kind", "FUNCTION")).getMessage().contains("does not store functions"));
            assertTrue(fails(w, Map.of("type", "prepare", "sql", "SELECT nope FROM t")).getMessage().contains("no such column"));
        }
        assertArrayEquals(before, Files.readAllBytes(file));
        for (String bad : List.of("jdbc:sqlite:" + dir.resolve("none.db"), url + "?open_mode=6", "jdbc:sqlite::memory:", "jdbc:sqlite:", "jdbc:sqlite:rel.db", "jdbc:sqlite:file:" + file))
            assertEquals(ErrorCode.CONNECTION_FAILED, failsToStartOrRead(TestDb.SQLITE, bad), bad);
        try (var s = Files.list(dir)) {
            assertEquals(1, s.count(), "creates no other files");
        }
    }

    /** The connection's [properties] cannot turn read-only off. */
    @Test void propertiesCannotTurnReadOnlyOff(@TempDir Path dir) throws Exception {
        String url = "jdbc:sqlite:" + dir.resolve("a.db");
        TestDb.SQLITE.run(url, "", "", "create table t(id int)");
        Map<String, Object> configure = Map.of("type", "configure", "use", "read", "url", url, "user", "", "password", "", "properties", Map.of("open_mode", "6", "Open_Mode", "6"));
        try (WorkerProcess w = new WorkerProcess(TestDb.workerJar(), TestDb.SQLITE.hello(), configure, T, TestDb.work())) {
            fails(w, query("INSERT INTO t VALUES (1)"));
        }
    }

    @Test void refusesBadStarts() throws Exception {
        Map<String, Object> hello = new HashMap<>(TestDb.PG.hello());
        hello.put("jars", List.of(Map.of("path", TestDb.PG.jarPath().toString(), "sha256", "00")));
        assertEquals(ErrorCode.DRIVER_FAILED, assertThrows(DbmcpException.class,
                () -> new WorkerProcess(TestDb.workerJar(), hello, Map.of(), T, TestDb.work())).code);
        try (WorkerProcess w = TestDb.PG.start(TestDb.PG.url(), "ro", "wrong-password")) {
            DbmcpException e = fails(w, query("SELECT 1"));
            assertEquals(ErrorCode.CONNECTION_FAILED, e.code);
            assertFalse(e.getMessage().contains("wrong-password"));
        }
    }

    @Test void diesWithoutTheHost() throws Exception {
        WorkerProcess w = TestDb.PG.start("ro");
        w.close();
        for (int i = 0; i < 50 && w.isAlive(); i++) Thread.sleep(50);
        assertFalse(w.isAlive());
        assertEquals(ErrorCode.DRIVER_FAILED, fails(w, query("SELECT 1")).code);
    }
}
