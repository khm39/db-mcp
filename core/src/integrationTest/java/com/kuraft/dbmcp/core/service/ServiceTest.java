package com.kuraft.dbmcp.core.service;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.Cancellation;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.TestHome;
import com.kuraft.dbmcp.core.service.Approver.Answer;
import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceTest {
    @TempDir Path dir;
    TestHome t;
    Service s;
    final TestClock clock = new TestClock();
    final List<String> asked = new ArrayList<>();
    final List<Boolean> offered = new ArrayList<>();
    Answer answer = Answer.ONCE;
    boolean available = true;

    static final class TestClock extends Clock {
        Instant now = Instant.now();
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId z) { return this; }
    }

    final Approver approver = new Approver() {
        @Override public boolean available() { return available; }
        @Override public Answer ask(String message, boolean offerSession) {
            asked.add(message);
            offered.add(offerSession);
            return answer;
        }
    };

    @BeforeEach void start() throws Exception {
        t = new TestHome(dir.resolve("home"));
        t.driver(TestDb.PG, "postgresql");
        t.driver(TestDb.MY, "mysql");
        t.driver(TestDb.H2, "h2");
        t.connection("pg", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", "");
        s = new Service(t.home, TestDb.workerJar(), clock);
    }

    @AfterEach void stop() { if (s != null) s.close(); }

    Caller caller(String session) { return new Caller("test", session, approver, new Cancellation()); }

    Map<String, Object> query(String connection, String session, String sql) throws DbmcpException {
        return s.query(caller(session), connection, sql, List.of(), null);
    }

    ErrorCode fails(org.junit.jupiter.api.function.Executable x) { return assertThrows(DbmcpException.class, x).code; }

    String logs() throws Exception {
        try (var files = Files.walk(t.home.logs())) {
            StringBuilder b = new StringBuilder();
            for (Path p : files.filter(Files::isRegularFile).toList()) b.append(Files.readString(p));
            return b.toString();
        }
    }

    @Test void readsWithoutAskingWhenTheAccountIsVerified() throws Exception {
        Map<String, Object> r = s.query(caller(null), "pg", "SELECT id, name FROM customers WHERE id = ?", List.of(5), null);
        assertEquals("[[5, customer 5]]", r.get("rows").toString());
        assertEquals(false, r.get("truncated"));
        assertEquals("development", r.get("environment"));
        assertTrue(asked.isEmpty());
        s.query(caller(null), "pg", "SELECT 'x' WHERE 'param-value' = ?", List.of("param-value"), null);
        String log = logs();
        assertTrue(log.contains("SELECT id, name FROM customers") && log.contains("\"decision\":\"allow\""));
        assertFalse(log.contains("customer 5") || log.contains("ro-secret-pw") || log.contains("jdbc:"), log);
    }

    @Test void pagesThroughTheHeldResult() throws Exception {
        Map<String, Object> r = query("pg", null, "SELECT id FROM orders ORDER BY id");
        assertEquals(100, ((List<?>) r.get("rows")).size());
        assertEquals("maxRowCount", r.get("truncatedBy"));
        String id = (String) r.get("resultSetId");
        int total = 100;
        while (r.get("nextOffset") != null) {
            r = s.fetch(caller(null), id, (Integer) r.get("nextOffset"));
            assertEquals("[" + (total + 1) + "]", ((List<?>) r.get("rows")).getFirst().toString());
            total += ((List<?>) r.get("rows")).size();
        }
        assertEquals(1000, total);
        assertEquals("heldRows", r.get("truncatedBy"));
        assertNotNull(r.get("hint"));
        clock.now = clock.now.plus(Duration.ofMinutes(11));
        assertEquals(ErrorCode.RESULT_EXPIRED, fails(() -> s.fetch(caller(null), id, 0)));
        // The limit on characters. Cuts long values, but never in the middle of a row
        Map<String, Object> wide = s.query(caller(null), "pg", "SELECT repeat('あ', 3000) a, g FROM generate_series(1, 300) g", List.of(), 1000);
        assertEquals("resultSize", wide.get("truncatedBy"));
        assertTrue(wide.toString().contains("… (3000 characters in total)"));
        int size = com.kuraft.dbmcp.wire.Frames.JSON.writeValueAsString(wide).length();
        assertTrue(size <= 20_000 && size > 15_000, "" + size);
        String columns = String.join(", ", java.util.Collections.nCopies(80, "repeat('x', 1000)"));
        Map<String, Object> one = query("pg", null, "SELECT " + columns);
        assertEquals(1, ((List<?>) one.get("rows")).size());
        assertTrue(com.kuraft.dbmcp.wire.Frames.JSON.writeValueAsString(one).length() <= 20_000);
    }

    @Test void longDescriptionsAreCut() throws Exception {
        t.connection("short", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", "[limits]\nmax_result_chars = 2500\n");
        Map<String, Object> request = Map.of("what", "describe", "objectNames", List.of("orders", "customers", "types_t", "parcels"));
        Map<String, Object> all = s.metadata(caller(null), "pg", "x", request), some = s.metadata(caller(null), "short", "x", request);
        assertEquals(4, ((List<?>) all.get("descriptions")).size());
        assertNull(all.get("omitted"));
        assertEquals(((List<?>) all.get("descriptions")).getFirst(), ((List<?>) some.get("descriptions")).getFirst(), "what is included is whole");
        assertTrue(some.get("omitted").toString().endsWith("public.types_t, public.parcels"), some.get("omitted").toString());
        Map<String, Object> wide = s.metadata(caller(null), "short", "x", Map.of("what", "describe", "objectNames", List.of("pg_catalog.pg_stat_activity", "parcels")));
        assertTrue(com.kuraft.dbmcp.wire.Frames.JSON.writeValueAsString(wide).length() <= 2500, wide.toString());
        assertTrue(wide.get("omitted").toString().endsWith("public.parcels"), wide.toString());
    }

    @Test void longEnumsAndViewsLeaveRoomForTheColumns() throws Exception {
        String url = TestDb.freshPostgresUrl();
        TestDb.PG.run(url, "admin", "admin-pw",
                "DO $$ BEGIN EXECUTE 'CREATE TYPE many AS ENUM (' || (SELECT string_agg(quote_literal('value number ' || g), ',') FROM generate_series(1, 2000) g) || ')'; END $$",
                "CREATE TABLE coded (id int, code many)", "GRANT SELECT ON coded TO ro",
                "DO $$ BEGIN EXECUTE 'CREATE VIEW longest AS SELECT ' || (SELECT string_agg('id + ' || g || ' AS column_' || g, ',') FROM generate_series(1, 200) g) || ' FROM orders WHERE status <> ' || quote_literal(repeat('x', 8000)); END $$",
                "GRANT SELECT ON longest TO ro");
        t.connection("long", "postgresql", url, "ro", "ro-secret-pw", "");
        Map<String, Object> coded = s.metadata(caller(null), "long", "x", Map.of("what", "describe", "objectName", "coded"));
        assertTrue(com.kuraft.dbmcp.wire.Frames.JSON.writeValueAsString(coded).length() <= 20_000);
        assertEquals(2, ((List<?>) coded.get("columns")).size());
        assertTrue(((List<?>) ((Map<?, ?>) coded.get("allowedValues")).get("code")).size() > 100, coded.toString());
        assertTrue(coded.get("omitted").toString().contains("code"), coded.toString());
        Map<String, Object> longest = s.metadata(caller(null), "long", "x", Map.of("what", "describe", "objectName", "longest"));
        assertTrue(com.kuraft.dbmcp.wire.Frames.JSON.writeValueAsString(longest).length() <= 20_000);
        assertEquals(200, ((List<?>) longest.get("columns")).size());
        assertTrue(longest.get("definition").toString().endsWith("…"));
    }

    @Test void heldResultsBelongToTheConversation() throws Exception {
        Map<String, Object> r = query("pg", "S1", "SELECT id FROM orders");
        String id = (String) r.get("resultSetId");
        assertEquals(ErrorCode.RESULT_EXPIRED, fails(() -> s.fetch(caller("S2"), id, 100)));
        assertEquals(ErrorCode.RESULT_EXPIRED, fails(() -> s.fetch(caller(null), id, 100)));
        assertEquals("[101]", ((List<?>) s.fetch(caller("S1"), id, 100).get("rows")).getFirst().toString().replaceAll("\\d+", "101"));
    }

    @Test void refusesEverythingButReads() throws Exception {
        assertEquals(ErrorCode.NOT_A_READ, fails(() -> query("pg", null, "DELETE FROM orders WHERE id = 1")));
        assertEquals(ErrorCode.NOT_A_READ, fails(() -> query("pg", null, "DROP TABLE orders")));
        assertEquals(ErrorCode.MULTIPLE_STATEMENTS, fails(() -> query("pg", null, "COMMIT; DELETE FROM orders")));
        assertEquals(ErrorCode.UNCLASSIFIED, fails(() -> query("pg", null, "SET TRANSACTION READ WRITE")));
        assertEquals(ErrorCode.SQL_ERROR, fails(() -> query("pg", null, "SELECT sneaky_write()")));
        assertEquals(ErrorCode.UNKNOWN_CONNECTION, fails(() -> query("nope", null, "SELECT 1")));
        assertEquals("[[5000]]", query("pg", null, "SELECT count(*) FROM orders").get("rows").toString());
    }

    @Test void denyAndAsk() throws Exception {
        t.connection("deny", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", "[permissions]\nread = \"deny\"\n");
        assertEquals(ErrorCode.NOT_PERMITTED, fails(() -> query("deny", null, "SELECT 1")));
        assertEquals(ErrorCode.NOT_PERMITTED, fails(() -> s.testConnection(caller(null), "deny")));
        assertEquals(ErrorCode.NOT_PERMITTED, fails(() -> s.metadata(caller(null), "deny", "x", Map.of("what", "schemas"))));

        t.connection("ask", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", "[permissions]\nread = \"ask\"\n");
        s.testConnection(caller(null), "ask");
        assertTrue(asked.isEmpty(), "testing the connection does not ask");
        query("ask", null, "SELECT id\n  FROM   customers\u202E WHERE id = 1".replace("\u202E", ""));
        assertEquals(1, asked.size());
        String[] lines = asked.getFirst().split("\n");
        assertEquals(3, lines.length);
        assertEquals("ask (development): Run a read", lines[0]);
        assertEquals("SELECT id FROM customers WHERE id = 1", lines[1]);
        assertTrue(lines[2].startsWith("Full SQL: "));
        assertEquals(List.of(false), offered, "without the ID of the conversation, allowing for the session is not offered");
        try (var left = Files.list(t.home.pending())) { assertEquals(0, left.count()); }
        assertEquals(ErrorCode.SQL_ERROR, fails(() -> query("ask", null, "SELECT no_such FROM customers")));
        assertEquals(1, asked.size(), "does not bother a person with wrong SQL");
        answer = Answer.DENIED;
        assertEquals(ErrorCode.APPROVAL_DECLINED, fails(() -> query("ask", null, "SELECT 1")));
        answer = Answer.NO_ANSWER;
        assertEquals(ErrorCode.APPROVAL_DECLINED, fails(() -> s.preview(caller(null), "ask", null, null, "orders", 5)));
        available = false;
        assertEquals(ErrorCode.APPROVAL_UNAVAILABLE, fails(() -> query("ask", null, "SELECT 1")));
    }

    @Test void theFormLeadsToEveryNameThatWillBeDescribed() throws Exception {
        t.connection("ask", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", "[permissions]\nread = \"ask\"\n");
        Map<String, Object> request = Map.of("what", "describe", "objectNames", List.of("orders"));
        s.metadata(caller(null), "ask", "Describe: orders", request);
        assertEquals("ask (development): Run a read\nDescribe: orders", asked.getLast());
        s.metadata(caller(null), "ask", "Describe: " + "orders, ".repeat(15) + "salaries", request);
        String[] lines = asked.getLast().split("\n");
        assertEquals(3, lines.length);
        assertTrue(lines[1].endsWith("…") && lines[2].startsWith("Full list: "), asked.getLast());
        try (var left = Files.list(t.home.pending())) { assertEquals(0, left.count()); }
    }

    @Test void sessionPermitLastsOnlyForTheConversation() throws Exception {
        String ask = "[permissions]\nread = \"ask\"\n";
        t.connection("ask", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", ask);
        t.connection("ask2", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", ask);
        answer = Answer.SESSION;
        query("ask", "S1", "SELECT 1");
        assertEquals(List.of(true), offered);
        query("ask", "S1", "SELECT 2");
        s.metadata(caller("S1"), "ask", "List schemas", Map.of("what", "schemas"));
        assertEquals(1, asked.size());
        query("ask2", "S1", "SELECT 1");
        assertEquals(2, asked.size(), "does not apply to other connections");
        query("ask", "S2", "SELECT 1");
        assertEquals(3, asked.size(), "does not apply to other conversations");
        query("ask", null, "SELECT 1");
        assertEquals(4, asked.size(), "not used if the conversation is not known");
        s.sessions.ended("S1");
        query("ask", "S1", "SELECT 1");
        assertEquals(5, asked.size(), "ends with /clear");
        clock.now = clock.now.plus(Duration.ofHours(8).plusMinutes(1));
        query("ask", "S1", "SELECT 1");
        assertEquals(6, asked.size(), "ends after 8 hours");
        t.connection("ask", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", ask + "[limits]\nmax_rows = 5\n");
        query("ask", "S1", "SELECT 1");
        assertEquals(7, asked.size(), "ends when the settings change");
    }

    @Test void noticesFromTheHook() {
        s.sessions.calling("S1", "t1");
        assertEquals("S1", s.sessions.sessionOf("t1"));
        assertNull(s.sessions.sessionOf("t1"), "only once");
        assertNull(s.sessions.sessionOf(null));
        s.sessions.calling("S1", "t2");
        s.sessions.ended("S1");
        assertNull(s.sessions.sessionOf("t2"));
        s.sessions.calling("S1", "t3");
        clock.now = clock.now.plus(Duration.ofMinutes(6));
        assertNull(s.sessions.sessionOf("t3"));
    }

    @Test void writableAccountsAreAsked() throws Exception {
        t.connection("rw", "postgresql", TestDb.PG.url(), "rw", "rw-secret-pw", "");
        query("rw", null, "SELECT 1");
        assertEquals(1, asked.size());
        assertTrue(asked.getFirst().contains("the account might be able to write"));
        t.connection("rw2", "postgresql", TestDb.PG.url(), "rw", "rw-secret-pw", "allow_unverified = true\n");
        query("rw2", null, "SELECT 1");
        assertEquals(1, asked.size());
        // Where the list of permissions does not tell, asks unless --write-test has passed
        String url = "jdbc:h2:" + dir.resolve("h2db") + ";AUTO_SERVER=TRUE";
        TestDb.H2.run(url, "sa", "x", "create user reader password 'r'");
        Entry h2 = t.connection("h2", "h2", url, "reader", "r", "");
        query("h2", null, "SELECT 1");
        assertEquals(2, asked.size());
        new Approvals(t.home).saveWriteTest(t.key, h2, new Approvals.WriteTest(true, true, true));
        query("h2", null, "SELECT 1");
        assertEquals(2, asked.size());
    }

    @Test void configurationChangesStopTheConnection() throws Exception {
        query("pg", null, "SELECT 1");
        Path file = t.home.connectionConfig("pg");
        Files.writeString(file, Files.readString(file) + "[limits]\nmax_rows = 10\n");
        DbmcpException x = assertThrows(DbmcpException.class, () -> query("pg", null, "SELECT 1"));
        assertEquals(ErrorCode.CONFIG_CHANGED, x.code);
        assertTrue(Service.describe(x).endsWith("db-mcp connection review pg"));
        assertTrue(s.listConnections().toString().contains("usable=false"));
        // If the settings are changed while waiting for the confirmation
        t.connection("ask", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", "[permissions]\nread = \"ask\"\n");
        Caller sneaky = new Caller("test", null, new Approver() {
            @Override public boolean available() { return true; }
            @Override public Answer ask(String m, boolean o) {
                try {
                    t.connection("ask", "postgresql", TestDb.PG.url(), "rw", "rw-secret-pw", "[permissions]\nread = \"ask\"\n");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return Answer.ONCE;
            }
        }, new Cancellation());
        assertEquals(ErrorCode.CONFIG_CHANGED, fails(() -> s.query(sneaky, "ask", "SELECT 1", List.of(), null)));
    }

    @Test void previewQuotesNames() throws Exception {
        assertEquals("[[7]]", s.preview(caller(null), "pg", null, null, "Odd \"Name", null).get("rows").toString());
        assertEquals(3, ((List<?>) s.preview(caller(null), "pg", "shop", "public", "ORDERS", 3).get("rows")).size());
        assertEquals(ErrorCode.SQL_ERROR, fails(() -> s.preview(caller(null), "pg", null, null, "orders; DROP TABLE orders", null)));
        t.connection("my", "mysql", TestDb.MY.url(), "ro", "ro-secret-pw", "");
        assertEquals("[[7]]", s.preview(caller(null), "my", null, null, "Odd `Name", null).get("rows").toString());
        assertEquals(3, ((List<?>) s.preview(caller(null), "my", "shop", null, "orders", 3).get("rows")).size());
        assertTrue(asked.isEmpty());
    }

    @Test void recentQueriesAndCancel() throws Exception {
        CompletableFuture<ErrorCode> done = CompletableFuture.supplyAsync(() -> fails(() -> query("pg", null, "SELECT pg_sleep(15)")));
        String id = null;
        for (int i = 0; i < 100 && id == null; i++) {
            Thread.sleep(50);
            String list = s.recentQueries("pg").toString();
            if (list.contains("status=running")) id = "q-1";
        }
        assertEquals(true, s.cancel(caller(null), id).get("stopped"));
        assertEquals(ErrorCode.CANCELLED, done.get());
        assertTrue(s.recentQueries("pg").toString().contains("status=cancelled"));
        assertEquals(false, s.cancel(caller(null), id).get("stopped"));
        assertEquals(ErrorCode.INVALID_ARGUMENT, fails(() -> s.cancel(caller(null), "q-99")));
    }

    @Test void explainsFailures() throws Exception {
        t.connection("badpw", "postgresql", TestDb.PG.url(), "ro", "wrong-password", "");
        DbmcpException x = assertThrows(DbmcpException.class, () -> query("badpw", null, "SELECT 1"));
        assertEquals(ErrorCode.CONNECTION_FAILED, x.code);
        assertTrue(Service.describe(x).endsWith("db-mcp doctor badpw"));
        assertFalse(Service.describe(x).contains("wrong-password"));
        t.connection("nopw", "postgresql", TestDb.PG.url(), "ro", "x", "");
        new com.kuraft.dbmcp.core.secret.Vault(t.home).remove("nopw");
        assertEquals(ErrorCode.SECRET_UNAVAILABLE, fails(() -> query("nopw", null, "SELECT 1")));
        Map<String, Object> test = s.testConnection(caller(null), "pg");
        assertEquals("verified", test.get("readAccount"));
        assertEquals("PostgreSQL", test.get("product"));
    }

    /** A password that was entered again, or a temporary one that was fetched again, is used right away. */
    @Test void aNewPasswordIsUsedAfterAFailure() throws Exception {
        Entry e = t.connection("pw", "postgresql", TestDb.PG.url(), "ro", "wrong-password", "");
        assertEquals(ErrorCode.CONNECTION_FAILED, fails(() -> query("pw", null, "SELECT 1")));
        new com.kuraft.dbmcp.core.secret.Vault(t.home).put(t.key, e.config(), com.kuraft.dbmcp.core.config.ConnectionConfig.Use.READ, "ro-secret-pw".toCharArray());
        assertEquals("[[1]]", query("pw", null, "SELECT 1").get("rows").toString());
    }

    @Test void aNewConfigurationDoesNotStopARunningCall() throws Exception {
        CompletableFuture<Object> running = CompletableFuture.supplyAsync(() -> {
            try {
                return query("pg", null, "SELECT 1 FROM pg_sleep(2)").get("rows");
            } catch (DbmcpException x) {
                return x.code + x.getMessage();
            }
        });
        Thread.sleep(1500);
        t.connection("pg", "postgresql", TestDb.PG.url(), "ro", "ro-secret-pw", "[limits]\nmax_rows = 5\n");
        assertEquals("[[2]]", query("pg", null, "SELECT 2").get("rows").toString());
        assertEquals("[[1]]", running.get().toString());
    }

    @Test void oneLineHidesNothing() {
        assertEquals("SELECT \uFFFD1", Text.oneLine("SELECT\n\t \u202E1", 50));
        assertEquals("ああ …", Text.oneLine("あああ", 5));
        assertEquals("[31m", Text.oneLine("\u001b[31m", 50).substring(1));
    }
}
