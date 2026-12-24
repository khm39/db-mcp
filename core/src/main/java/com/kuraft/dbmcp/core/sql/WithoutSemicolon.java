package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.sql.SqlLexer.Token;
import com.kuraft.dbmcp.core.sql.SqlLexer.Type;
import java.util.List;
import java.util.Set;

/**
 * SQL Serverは、; がなくても次の文を続けて実行する。「SELECT 1 EXEC p」は2文になる。
 * 製品が分からない接続先で、2つめの文の始まりになりうる単語を探す。
 */
final class WithoutSemicolon {
    /** どこに出てきても、読み取りや1つの変更の一部とは考えにくい単語。 */
    private static final Set<String> NEVER = Set.of("EXEC", "EXECUTE", "COMMIT", "ROLLBACK", "GRANT", "REVOKE", "DENY", "BACKUP", "RESTORE", "DBCC", "KILL",
            "SHUTDOWN", "RECONFIGURE", "WAITFOR", "BULK", "WRITETEXT", "UPDATETEXT", "RECEIVE");
    private static final Set<String> CHANGES = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "TRUNCATE");
    private static final Set<String> DEFINITIONS = Set.of("CREATE", "ALTER", "DROP");
    /** この単語の後ろの変更は、前の文の一部。ON DELETE CASCADE、WHEN MATCHED THEN UPDATE、BEFORE INSERT OR UPDATE など。 */
    private static final Set<String> CONTINUES = Set.of("ON", "THEN", "DO", "KEY", "FOR", "BEFORE", "AFTER", "OF", "OR");
    /** ALTER TABLE … の中で、CREATE、ALTER、DROP の後ろに来る単語。 */
    private static final Set<String> PARTS = Set.of("COLUMN", "CONSTRAINT", "DEFAULT", "PRIMARY", "FOREIGN", "CHECK", "PARTITION", "IDENTITY", "EXPRESSION", "UNIQUE");

    private WithoutSemicolon() {}

    /** 2つめの文の始まりに見える単語。なければ null。start は、1つめの文の始まり。 */
    static String second(List<Token> t, int start) {
        boolean with = t.get(start).is("WITH");
        boolean definition = DEFINITIONS.contains(t.get(start).text());
        for (int i = start + 1; i < t.size(); i++) {
            Token x = t.get(i);
            if (x.type() != Type.WORD) continue;
            Token before = t.get(i - 1);
            if (NEVER.contains(x.text())) return x.text();
            // WITH … の後ろには、変更が1つ続く。2つ以上あるかどうかは、件数を確かめられるかの判定で調べる。
            if (CHANGES.contains(x.text()) && !with && x.depth() == 0 && !CONTINUES.contains(before.text())) return x.text();
            if (!DEFINITIONS.contains(x.text())) continue;
            boolean part = definition && i + 1 < t.size() && (PARTS.contains(t.get(i + 1).text()) || t.get(i + 1).type() == Type.QUOTED);
            boolean showCreate = t.get(start).is("SHOW") && i == start + 1;
            if (!part && !showCreate) return x.text();
        }
        return null;
    }
}
