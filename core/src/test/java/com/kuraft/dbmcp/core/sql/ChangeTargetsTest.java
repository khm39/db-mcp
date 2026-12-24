package com.kuraft.dbmcp.core.sql;

import static com.kuraft.dbmcp.core.sql.Dialect.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class ChangeTargetsTest {
    static void matches(String sql, String select, Integer... parameters) {
        ChangeTargets.MatchedRows m = ChangeTargets.read(sql, POSTGRESQL).matched();
        assertNotNull(m, sql);
        assertEquals(select, m.sql(), sql);
        assertEquals(List.of(parameters), m.parameters(), sql);
    }

    @Test void readsTheRowsThatWillChange() {
        matches("UPDATE t SET a = ?, b = (SELECT ? FROM x) WHERE id = ? AND c = ?;", "SELECT * FROM t WHERE id = ? AND c = ?", 2, 3);
        matches("update s.\"T 1\" as x set a = 1", "SELECT * FROM s.\"T 1\" as x");
        matches("DELETE FROM t WHERE a = '? WHERE' AND b = ? RETURNING id, ?", "SELECT * FROM t WHERE a = '? WHERE' AND b = ?", 0);
        matches("DELETE FROM ONLY s.t USING u, v WHERE u.a = ?", "SELECT t.* FROM ONLY s.t, u, v WHERE u.a = ?", 0);
        matches("UPDATE t x SET a = ? FROM (SELECT ? AS b) u WHERE x.b = u.b", "SELECT x.* FROM t x, (SELECT ? AS b) u WHERE x.b = u.b", 1);
        matches("UPDATE t SET a = b IS DISTINCT FROM c WHERE d = ?", "SELECT * FROM t WHERE d = ?", 0);
        matches("WITH w AS (SELECT ? AS b) UPDATE t SET a = ? WHERE c IN (SELECT b FROM w)", "WITH w AS (SELECT ? AS b) SELECT * FROM t WHERE c IN (SELECT b FROM w)", 0);
        matches("DELETE FROM t WHERE a = ?::int AND b = c::text", "SELECT * FROM t WHERE a = ?::int AND b = c::text", 0);
        matches("DELETE FROM t WHERE data ?? 'k' AND a = ?", "SELECT * FROM t WHERE data ?? 'k' AND a = ?", 0);
    }

    @Test void givesUpWhenUnsure() {
        for (String sql : List.of("INSERT INTO t VALUES (1)", "MERGE INTO t USING s ON 1 = 1 WHEN MATCHED THEN DELETE", "DELETE FROM t WHERE a = 1 ORDER BY b LIMIT 1", "UPDATE a, b SET a.x = b.x",
                "UPDATE a JOIN b ON a.i = b.i SET a.x = 1", "DELETE t FROM t JOIN u ON 1 = 1", "WITH w AS (SELECT 1) INSERT INTO t SELECT * FROM w", "UPDATE t WHERE a = 1", "DELETE FROM"))
            assertNull(ChangeTargets.read(sql, POSTGRESQL).matched(), sql);
        for (String sql : List.of("UPDATE t SET a = ?2 WHERE b = ?1", "UPDATE t SET a = :a WHERE b = :b", "DELETE FROM t WHERE b = @b", "DELETE FROM t WHERE b = $b"))
            assertNull(ChangeTargets.read(sql, SQLITE).matched(), sql);
        assertNull(ChangeTargets.read("DELETE FROM t WHERE a = '\\' AND b = '", MYSQL).matched(), "there is more than one reading");
    }

    @Test void namesTheTablesThatWillBeEmptied() {
        assertEquals(List.of("a", "s.\"b c\""), ChangeTargets.read("TRUNCATE TABLE a, s.\"b c\" RESTART IDENTITY CASCADE", H2).emptied());
        assertEquals(List.of("t"), ChangeTargets.read("truncate t", H2).emptied());
        assertEquals(List.of("a", "b"), ChangeTargets.read("DROP TABLE IF EXISTS a, b CASCADE;", H2).emptied());
        assertEquals(List.of(), ChangeTargets.read("DROP VIEW v", H2).emptied());
        assertNull(ChangeTargets.read("DROP SCHEMA s CASCADE", H2).emptied());
        assertNull(ChangeTargets.read("TRUNCATE TABLE a b", H2).emptied());
        assertNull(ChangeTargets.read("DROP", H2).emptied());
    }
}
