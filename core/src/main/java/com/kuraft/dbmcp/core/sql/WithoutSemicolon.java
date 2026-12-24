package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.sql.SqlLexer.Token;
import com.kuraft.dbmcp.core.sql.SqlLexer.Type;
import java.util.List;
import java.util.Set;

/**
 * SQL Server runs the next statement even without a ; before it. "SELECT 1 EXEC p" is two statements.
 * For a connection whose product is not known, looks for words that could start a second statement.
 */
final class WithoutSemicolon {
    /** Words that are unlikely to be part of a read or a single change, wherever they appear. */
    private static final Set<String> NEVER = Set.of("EXEC", "EXECUTE", "COMMIT", "ROLLBACK", "GRANT", "REVOKE", "DENY", "BACKUP", "RESTORE", "DBCC", "KILL",
            "SHUTDOWN", "RECONFIGURE", "WAITFOR", "BULK", "WRITETEXT", "UPDATETEXT", "RECEIVE");
    private static final Set<String> CHANGES = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "TRUNCATE");
    private static final Set<String> DEFINITIONS = Set.of("CREATE", "ALTER", "DROP");
    /** A change after one of these words is part of the statement before it. For example ON DELETE CASCADE, WHEN MATCHED THEN UPDATE and BEFORE INSERT OR UPDATE. */
    private static final Set<String> CONTINUES = Set.of("ON", "THEN", "DO", "KEY", "FOR", "BEFORE", "AFTER", "OF", "OR");
    /** Words that follow CREATE, ALTER or DROP inside ALTER TABLE …. */
    private static final Set<String> PARTS = Set.of("COLUMN", "CONSTRAINT", "DEFAULT", "PRIMARY", "FOREIGN", "CHECK", "PARTITION", "IDENTITY", "EXPRESSION", "UNIQUE");

    private WithoutSemicolon() {}

    /** The word that looks like the start of a second statement, or null. start is where the first statement starts. */
    static String second(List<Token> t, int start) {
        boolean with = t.get(start).is("WITH");
        boolean definition = DEFINITIONS.contains(t.get(start).text());
        for (int i = start + 1; i < t.size(); i++) {
            Token x = t.get(i);
            if (x.type() != Type.WORD) continue;
            Token before = t.get(i - 1);
            if (NEVER.contains(x.text())) return x.text();
            // One change follows WITH …. Whether there are two or more is checked when deciding if the rows can be counted.
            if (CHANGES.contains(x.text()) && !with && x.depth() == 0 && !CONTINUES.contains(before.text())) return x.text();
            if (!DEFINITIONS.contains(x.text())) continue;
            boolean part = definition && i + 1 < t.size() && (PARTS.contains(t.get(i + 1).text()) || t.get(i + 1).type() == Type.QUOTED);
            boolean showCreate = t.get(start).is("SHOW") && i == start + 1;
            if (!part && !showCreate) return x.text();
        }
        return null;
    }
}
