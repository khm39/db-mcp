package dbmcp.core.sql;

import static dbmcp.core.sql.Dialect.*;
import static dbmcp.core.sql.SqlKind.*;
import static org.junit.jupiter.api.Assertions.*;

import dbmcp.core.DbmcpException;
import dbmcp.core.ErrorCode;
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
        all(CHANGE, "INSERT INTO t VALUES (1)", "UPDATE t SET a = 1 WHERE id = 2", "DELETE FROM t WHERE id IN (SELECT 1)", "REPLACE INTO t VALUES (1)",
                "MERGE INTO t USING s ON t.a = s.a WHEN MATCHED THEN DELETE", "INSERT INTO t VALUES (1) ON CONFLICT (a) DO UPDATE SET a = 2",
                "WITH d AS (DELETE FROM t WHERE a = 1 RETURNING *) SELECT * FROM d", "WITH s AS (SELECT 1) INSERT INTO t SELECT * FROM s");
        all(RISKY_CHANGE, "UPDATE t SET a = 1", "DELETE FROM t", "TRUNCATE t", "UPDATE t SET a = (SELECT b FROM s WHERE s.id = 1)",
                "WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d WHERE a = 1", "UPDATE t SET a = 'WHERE'", "DELETE FROM t -- WHERE id = 1");
        all(SCHEMA, "CREATE TABLE t (id int)", "ALTER TABLE t ADD c int", "DROP TABLE t", "CREATE TABLE t AS SELECT 1");
        assertEquals(EnumSet.of(CHANGE, RISKY_CHANGE), assertDoesNotThrow(() ->
                SqlClassifier.classify("WITH a AS (DELETE FROM t RETURNING *) INSERT INTO u SELECT * FROM a", POSTGRESQL)));
    }

    @Test void refusals() {
        allRefused(ErrorCode.UNCLASSIFIED, "", "  ", "-- だけ", ";", "CALL p()", "DO $$ BEGIN END $$", "GRANT SELECT ON t TO u", "SET x = 1", "COMMIT", "BEGIN", "ROLLBACK",
                "COPY t TO '/tmp/x'", "LOCK TABLE t", "EXEC sp_who", "{call p()}", "PRAGMA x", "ATTACH 'a'", "LOAD DATA INFILE 'x' INTO TABLE t", "HANDLER t OPEN", "USE db",
                "SELECT * INTO x FROM t", "SELECT 1 INTO OUTFILE '/tmp/x'", "SELECT * FROM t FOR UPDATE", "SELECT * FROM t WHERE a = 1 FOR NO KEY UPDATE",
                "WITH a AS (SELECT 1) SELECT * FROM a FOR UPDATE", "WITH a AS (SELECT 1) SELECT * INTO x FROM a",
                "EXPLAIN ANALYZE SELECT 1", "EXPLAIN (ANALYZE, BUFFERS) SELECT 1", "EXPLAIN (VERBOSE, analyse) SELECT 1", "DESC ANALYZE SELECT 1",
                "EXPLAIN DELETE FROM t", "SELECT 'x", "SELECT \"x", "SELECT 1 /* x", "SELECT 1 /*! INTO OUTFILE '/tmp/x' */", "SELECT /*!50000 1 */", "SELECT 1 /*M!100100 INTO @x */",
                "SELECT 1\0", "SELECT update FROM t", "SELECT 1INTO OUTFILE '/tmp/x'", "SELECT 1.5INTO x", "SELECT * FROM FINAL TABLE (INSERT INTO t VALUES (1))",
                "CREATE USER u", "ALTER ROLE r SUPERUSER", "ALTER SYSTEM SET x = 1", "DROP USER u");
        allRefused(ErrorCode.MULTIPLE_STATEMENTS, "SELECT 1; SELECT 2", "SELECT 1; COMMIT;", "COMMIT; INSERT INTO t VALUES (1)", "SELECT 1;; ", "SELECT 1 /* a */ ; /* b */ DROP TABLE t");
    }

    /** 方言の読み違いで、隠れた文を見逃さないか。 */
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

    /** 部品をでたらめにつないでも、JSqlParserが変更と読むSQLを読み取りと認めない。 */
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
                continue; // 相手が読めないSQLでは比べられない
            }
            parsed++;
            assertEquals(1, statements.size(), sql);
            assertInstanceOf(Select.class, statements.getFirst(), sql);
        }
        assertTrue(parsed > 300, "比べた数が少なすぎる: " + parsed + " / " + reads);
    }
}
