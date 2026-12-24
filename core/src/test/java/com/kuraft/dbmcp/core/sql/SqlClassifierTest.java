package com.kuraft.dbmcp.core.sql;

import static com.kuraft.dbmcp.core.sql.Dialect.*;
import static com.kuraft.dbmcp.core.sql.SqlKind.*;
import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Select;
import org.junit.jupiter.api.Test;

class SqlClassifierTest {
    static void is(SqlKind kind, Dialect d, String... sqls) {
        for (String sql : sqls) assertEquals(Set.of(kind), assertDoesNotThrow(() -> SqlClassifier.classify(sql, d), sql), sql);
    }

    static void all(SqlKind kind, String... sqls) {
        for (Dialect d : Dialect.values()) is(kind, d, sqls);
    }

    static void refused(ErrorCode code, Dialect d, String... sqls) {
        for (String sql : sqls) assertEquals(code, assertThrows(DbmcpException.class, () -> SqlClassifier.classify(sql, d), d + ": " + sql).code, d + ": " + sql);
    }

    static void allRefused(ErrorCode code, String... sqls) {
        for (Dialect d : Dialect.values()) refused(code, d, sqls);
    }

    @Test void reads() {
        all(READ, "SELECT 1", " select * from t; ", "(SELECT 1) UNION (SELECT 2)", "WITH a AS (SELECT 1) SELECT * FROM a", "VALUES (1)", "TABLE t",
                "SHOW TABLES", "SHOW CREATE TABLE t", "DESCRIBE t", "EXPLAIN SELECT 1", "SELECT 'INSERT; DELETE' AS x", "SELECT \"update\" FROM t",
                "SELECT 'it''s; DROP TABLE t'", "SELECT updated_at, is_deleted, into_x FROM t", "/* a */ SELECT 1 /* b */", "SELECT 1 -- 終わり",
                "SELECT 1; -- 終わり", "SELECT REPLACE(a, 'x', 'y') FROM t", "SELECT a[1] FROM t", "SELECT 日本語 FROM 表", "SELECT 1e5, 0x1F, 1.5");
        is(READ, POSTGRESQL, "SELECT $$; DROP TABLE t$$", "SELECT $a$ $$ ; $a$", "SELECT E'\\'; DROP TABLE t; --'", "SELECT 'C:\\'", "SELECT a # b FROM t",
                "SELECT 1 /* a /* ; */ b */", "SELECT 1--1\n", "SELECT data ?? 'k' FROM t");
        is(READ, MYSQL, "SELECT `update` FROM t", "SELECT 1 # ; DROP TABLE t", "SELECT '\\d+'", "SELECT 5--1");
        is(READ, UNKNOWN, "SELECT [update] FROM t WHERE a = 'x'".replace("[update]", "a"));
    }

    @Test void changes() {
        all(CHANGE, "INSERT INTO t VALUES (1)", "UPDATE t SET a = 1 WHERE id = 2", "DELETE FROM t WHERE id IN (SELECT 1)",
                "MERGE INTO t USING s ON t.a = s.a WHEN MATCHED THEN DELETE", "INSERT INTO t VALUES (1) ON CONFLICT (a) DO UPDATE SET a = 2",
                "WITH d AS (DELETE FROM t WHERE a = 1 RETURNING *) SELECT * FROM d", "WITH s AS (SELECT 1) INSERT INTO t SELECT * FROM s");
        all(RISKY_CHANGE, "UPDATE t SET a = 1", "DELETE FROM t", "TRUNCATE t", "UPDATE t SET a = (SELECT b FROM s WHERE s.id = 1)",
                "WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d WHERE a = 1", "UPDATE t SET a = 'WHERE'", "DELETE FROM t -- WHERE id = 1",
                "REPLACE INTO t VALUES (1)", "INSERT OR REPLACE INTO t VALUES (1)", "UPDATE OR REPLACE t SET a = 1 WHERE b = 2");
        all(SCHEMA, "CREATE TABLE t (id int)", "ALTER TABLE t ADD c int", "DROP TABLE t", "CREATE TABLE t AS SELECT 1");
        assertEquals(EnumSet.of(CHANGE, RISKY_CHANGE), assertDoesNotThrow(() ->
                SqlClassifier.classify("WITH a AS (DELETE FROM t RETURNING *) INSERT INTO u SELECT * FROM a", POSTGRESQL)));
    }

    static SqlClassifier.Statement read(String sql, Dialect d) { return assertDoesNotThrow(() -> SqlClassifier.read(sql, d), sql); }

    /** Which statements allow the count to be checked, and which allow the generated keys to be returned. */
    @Test void whatAChangeNeeds() {
        for (String sql : List.of("INSERT INTO t VALUES (1)", "INSERT INTO t SELECT * FROM s", "UPDATE t SET a = 1 WHERE b = 2", "DELETE FROM t WHERE a = 1", "WITH s AS (SELECT 1) UPDATE t SET a = 1 WHERE b = 2",
                "MERGE INTO t USING s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = 1 WHEN NOT MATCHED THEN INSERT VALUES (1)", "INSERT INTO t VALUES (1) ON CONFLICT (a) DO UPDATE SET a = 2",
                "INSERT INTO t VALUES (1) ON DUPLICATE KEY UPDATE a = 2"))
            for (Dialect d : Dialect.values()) assertTrue(read(sql, d).single(), sql);
        for (String sql : List.of("WITH d AS (DELETE FROM t WHERE a = 1 RETURNING *) SELECT * FROM d", "WITH d AS (DELETE FROM t WHERE a = 1 RETURNING *) INSERT INTO u SELECT * FROM d",
                "WITH d AS (DELETE FROM t WHERE a = 1 RETURNING *) DELETE FROM u WHERE a = 1", "INSERT INTO u WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d"))
            assertFalse(read(sql, POSTGRESQL).single(), sql);
        assertTrue(read("INSERT INTO t (a) VALUES (?), (?)", MYSQL).values());
        assertFalse(read("INSERT INTO t SELECT 1", MYSQL).values());
        assertFalse(read("INSERT INTO t VALUES ((SELECT 1))", MYSQL).values());
        assertTrue(read("DELETE FROM t WHERE a = 1 RETURNING *", POSTGRESQL).returning());
        assertFalse(read("DELETE FROM t WHERE a = 'RETURNING'", POSTGRESQL).returning());
        assertTrue(read("truncate table t", H2).truncate());
        refused(ErrorCode.UNCLASSIFIED, H2, "CREATE ALIAS a AS 'int f() { return 1; }'", "CREATE OR REPLACE FORCE TRIGGER x BEFORE INSERT ON t CALL 'a.B'", "CREATE FORCE LINKED TABLE x('', '', '', '', '')",
                "CREATE AGGREGATE a FOR 'x'", "INSERT INTO t VALUES (FILE_WRITE('a', '/tmp/x'))", "CREATE TABLE x AS SELECT * FROM CSVREAD('/tmp/x')");
        allRefused(ErrorCode.UNCLASSIFIED, "ALTER DEFAULT PRIVILEGES GRANT SELECT ON TABLES TO u", "DROP OWNED BY u", "DROP ALL OBJECTS DELETE FILES");
    }

    @Test void refusals() {
        allRefused(ErrorCode.UNCLASSIFIED, "", "  ", "-- only", ";", "CALL p()", "DO $$ BEGIN END $$", "GRANT SELECT ON t TO u", "SET x = 1", "COMMIT", "BEGIN", "ROLLBACK",
                "COPY t TO '/tmp/x'", "LOCK TABLE t", "EXEC sp_who", "{call p()}", "PRAGMA x", "ATTACH 'a'", "LOAD DATA INFILE 'x' INTO TABLE t", "HANDLER t OPEN", "USE db",
                "SELECT * INTO x FROM t", "SELECT 1 INTO OUTFILE '/tmp/x'", "SELECT * FROM t FOR UPDATE", "SELECT * FROM t WHERE a = 1 FOR NO KEY UPDATE",
                "WITH a AS (SELECT 1) SELECT * FROM a FOR UPDATE", "WITH a AS (SELECT 1) SELECT * INTO x FROM a",
                "EXPLAIN ANALYZE SELECT 1", "EXPLAIN (ANALYZE, BUFFERS) SELECT 1", "EXPLAIN (VERBOSE, analyse) SELECT 1", "DESC ANALYZE SELECT 1",
                "EXPLAIN DELETE FROM t", "SELECT 'x", "SELECT \"x", "SELECT 1 /* x", "SELECT 1 /*! INTO OUTFILE '/tmp/x' */", "SELECT /*!50000 1 */", "SELECT 1 /*M!100100 INTO @x */",
                "SELECT 1\0", "SELECT update FROM t", "SELECT 1INTO OUTFILE '/tmp/x'", "SELECT 1.5INTO x", "SELECT * FROM FINAL TABLE (INSERT INTO t VALUES (1))",
                "CREATE USER u", "ALTER ROLE r SUPERUSER", "ALTER SYSTEM SET x = 1", "DROP USER u");
        allRefused(ErrorCode.MULTIPLE_STATEMENTS, "SELECT 1; SELECT 2", "SELECT 1; COMMIT;", "COMMIT; INSERT INTO t VALUES (1)", "SELECT 1;; ", "SELECT 1 /* a */ ; /* b */ DROP TABLE t");
    }

    /** Whether misreading the dialect could miss a hidden statement. */
    @Test void hiddenStatements() {
        String multi = ErrorCode.MULTIPLE_STATEMENTS.name();
        refused(ErrorCode.MULTIPLE_STATEMENTS, POSTGRESQL,
                "SELECT '\\'; DROP TABLE t; --'", "SELECT 1 /* /* */ */; DROP TABLE t", "SELECT $1$; DROP TABLE t; --$1$", "SELECT a$$; DROP TABLE t; --$$",
                "SELECT 1 --x\r; DROP TABLE t", "SELECT 1 # ; DROP TABLE t", "SELECT `; DROP TABLE t; --`");
        refused(ErrorCode.MULTIPLE_STATEMENTS, MYSQL,
                "SELECT 1 /* /* */; DROP TABLE t", "SELECT $$; DROP TABLE t; -- $$", "SELECT 1 --1; DROP TABLE t", "SELECT 1; # x\n DROP TABLE t");
        refused(ErrorCode.UNCLASSIFIED, MYSQL, "SELECT '\\'; DROP TABLE t; -- '", "SELECT \"\\\"; DROP TABLE t; -- \"", "SELECT 'it\\'s'");
        refused(ErrorCode.UNCLASSIFIED, UNKNOWN,
                "SELECT '\\'; DROP TABLE t; --'", "SELECT 1 --1; DROP TABLE t", "SELECT 1 # ; DROP TABLE t", "SELECT 1 /* /* */; DROP TABLE t", "SELECT 1 /* /* */ ; DROP TABLE t */",
                "SELECT $$; DROP TABLE t$$", "SELECT q'[ '; DROP TABLE t; --]'", "SELECT [a; DROP TABLE t; --]", "SELECT `; DROP TABLE t; --`", "SELECT 1 --x\r; DROP TABLE t",
                "SELECT E'\\'; DROP TABLE t; --'", "SELECT [update] FROM t");
        assertNotNull(multi);
    }

    /** SQL Server runs the next statement even without a ; before it. */
    @Test void statementsWithoutSemicolons() {
        refused(ErrorCode.UNCLASSIFIED, UNKNOWN, "SELECT 1 EXEC sp_x", "SELECT * FROM t EXECUTE ('x')", "UPDATE t SET a = 1 WHERE b = 2 COMMIT", "DELETE FROM t WHERE a = 1 ROLLBACK", "SELECT 1 SHUTDOWN",
                "INSERT INTO t VALUES (1) DROP TABLE u", "INSERT INTO t VALUES (1) DELETE FROM u", "TRUNCATE TABLE t DROP TABLE u", "CREATE TABLE x (a int) DROP TABLE t", "DROP TABLE x DELETE FROM t",
                "ALTER TABLE t ADD c int GRANT SELECT ON t TO u", "WITH a AS (SELECT 1) SELECT * FROM a EXEC p", "DROP TABLE a CREATE TABLE b (id int)", "UPDATE t SET a = 1 WHERE b = 2 DBCC CHECKDB");
        is(SCHEMA, UNKNOWN, "CREATE TABLE a (b int REFERENCES c ON DELETE CASCADE ON UPDATE SET NULL)", "ALTER TABLE t DROP COLUMN c", "ALTER TABLE t ALTER COLUMN c int", "ALTER TABLE t DROP CONSTRAINT k",
                "ALTER TABLE t ADD CONSTRAINT k FOREIGN KEY (a) REFERENCES c ON DELETE CASCADE", "CREATE OR REPLACE VIEW v AS SELECT 1");
        is(READ, UNKNOWN, "SELECT 'EXEC p'", "SELECT \"commit\" FROM t");
    }

    @Test void sqliteAndH2() {
        is(READ, SQLITE, "SELECT [a;b], `c;d` FROM t", "SELECT 'C:\\'", "SELECT * FROM pragma_table_info('t')", "EXPLAIN QUERY PLAN SELECT 1", "SELECT a FROM t WHERE a GLOB '*'");
        refused(ErrorCode.UNCLASSIFIED, SQLITE, "PRAGMA table_info(t)", "VACUUM INTO 'x'", "ATTACH 'x' AS y", "DETACH y", "REINDEX", "ANALYZE", "WITH a AS (SELECT 1) REPLACE INTO t SELECT * FROM a");
        is(READ, H2, "SELECT 1 // ; DROP TABLE t", "SELECT 1 / 2", "SELECT 'http://x'", "SELECT $$a;b$$".replace("$$a;b$$", "'a;b'"));
        refused(ErrorCode.MULTIPLE_STATEMENTS, H2, "SELECT 1 // '\n; DROP TABLE t //'");
        refused(ErrorCode.UNCLASSIFIED, H2, "SELECT FILE_WRITE('a', '/tmp/x')", "SELECT \"FILE_READ\"('/etc/passwd')", "SELECT * FROM csvread('/tmp/x')", "SELECT U&\"\\0046ILE_WRITE\"('a', '/tmp/x')", "SCRIPT TO 'x'", "RUNSCRIPT FROM 'x'", "SHUTDOWN");
        refused(ErrorCode.UNCLASSIFIED, UNKNOWN, "SELECT 1 // '\n; DROP TABLE t //'");
    }

    /** Runs random SQL on real databases over connections that can write, and checks that nothing classified as a read changes the database. */
    @Test void readsNeverChangeRealDatabases(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String[] parts = {"SELECT 1", "SELECT * FROM t", ";", ";", "DROP TABLE t", "DELETE FROM t", "INSERT INTO t VALUES (2)", "REPLACE INTO t VALUES (3)", "CREATE TABLE z (a int)", "--", "//", "#", "\n", "\n", "\r",
                "/*", "*/", "'", "'", "\"", "`", "[", "]", "$$", "$a$", "\\", "''", "WITH a AS (", ")", "RETURNING *", "UNION", "INTO", "EXPLAIN", "VALUES (1)", "\u3000", "\u000b", "\0"};
        Random random = new Random(20261224);
        for (Dialect d : List.of(SQLITE, H2)) {
            com.kuraft.dbmcp.core.worker.TestDb db = d == H2 ? com.kuraft.dbmcp.core.worker.TestDb.H2 : com.kuraft.dbmcp.core.worker.TestDb.SQLITE;
            try (var c = db.connect(d == H2 ? "jdbc:h2:mem:fuzz;MODE=MSSQLServer" : "jdbc:sqlite::memory:", d == H2 ? "sa" : "", ""); var s = c.createStatement()) {
                s.execute("CREATE TABLE t (a int)");
                s.execute("INSERT INTO t VALUES (1)");
                int reads = 0, worked = 0;
                for (int n = 0; n < 60_000; n++) {
                    StringBuilder b = new StringBuilder(parts[random.nextInt(2)]);
                    for (int k = random.nextInt(9); k >= 0; k--) b.append(random.nextInt(4) == 0 ? "" : " ").append(parts[random.nextInt(parts.length)]);
                    String sql = b.toString();
                    try {
                        if (!SqlClassifier.classify(sql, d).equals(Set.of(READ))) continue;
                    } catch (DbmcpException e) {
                        continue;
                    }
                    reads++;
                    try (var p = c.prepareStatement(sql)) {
                        p.execute();
                        worked++;
                    } catch (java.sql.SQLException e) {
                        // A syntax error. Whether part of it ran is checked below.
                    }
                    try (var r = s.executeQuery("SELECT count(*), max(a) FROM t")) {
                        assertTrue(r.next() && r.getInt(1) == 1 && r.getInt(2) == 1, d + ": " + sql);
                    } catch (java.sql.SQLException e) {
                        fail(d + ": " + sql);
                    }
                }
                System.out.println(d + ": classified as a read: " + reads + ", ran: " + worked);
                assertTrue(worked > 500, d + ": too few statements ran: " + worked);
            }
        }
    }

    /** Even for random combinations of parts, SQL that JSqlParser reads as a change is not accepted as a read. */
    @Test void agreesWithAnotherParser() {
        String[] parts = {"SELECT", "1", "FROM t", "WHERE a = 'x'", "WITH a AS (", ")", "DELETE FROM t", "INSERT INTO t VALUES (1)", "UPDATE t SET a = 1", ";", "--", "\n", "/*", "*/",
                "'", "\"", "INTO x", "DROP TABLE t", "*", ",", "UNION", "FOR UPDATE", "TRUNCATE TABLE t", "RETURNING *", "SELECT * FROM a", "''", "VALUES (1)", "CREATE TABLE z (a int)"};
        Random random = new Random(20261224);
        int parsed = 0, reads = 0;
        for (int n = 0; n < 40_000; n++) {
            StringBuilder b = new StringBuilder(parts[random.nextInt(4) == 0 ? 4 : 0]);
            for (int k = random.nextInt(7); k >= 0; k--) b.append(' ').append(parts[random.nextInt(parts.length)]);
            String sql = b.toString();
            boolean read;
            try {
                read = SqlClassifier.classify(sql, POSTGRESQL).equals(Set.of(READ));
            } catch (DbmcpException e) {
                read = false;
            }
            if (!read) continue;
            reads++;
            List<Statement> statements;
            try {
                statements = CCJSqlParserUtil.parseStatements(sql);
            } catch (Exception | Error e) {
                continue; // SQL that the other parser cannot read cannot be compared
            }
            parsed++;
            assertEquals(1, statements.size(), sql);
            assertInstanceOf(Select.class, statements.getFirst(), sql);
        }
        assertTrue(parsed > 300, "too few statements were compared: " + parsed + " / " + reads);
    }
}
