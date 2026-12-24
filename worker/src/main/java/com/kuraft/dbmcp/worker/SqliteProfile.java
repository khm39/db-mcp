package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** アカウントのないDB。ファイルを読み取り専用で開くことで、書き込みを防ぐ。 */
final class SqliteProfile extends Profile {
    private static final String PREFIX = "jdbc:sqlite:";

    @Override void accept(String url) throws Failure {
        String file = url.startsWith(PREFIX) ? url.substring(PREFIX.length()) : "";
        // ? の後ろの設定は、下で決める「読み取り専用」より優先されることがある。
        if (file.contains("?")) throw new Failure("CONNECTION_FAILED", "SQLiteの接続URLでは ? より後ろの設定を使えません。[properties] に書いてください");
        // Path を使うと、端末の文字コードの設定によっては日本語の名前で失敗する。
        if (!file.matches("(?s)(/|[A-Za-z]:[/\\\\]|\\\\\\\\).+")) throw new Failure("CONNECTION_FAILED", "SQLiteの接続URLは jdbc:sqlite: の後ろに、DBのファイルの場所を / などから始まる完全な形で書いてください");
    }

    /** SQLITE_OPEN_READONLY。ファイルがなければ、作らずに失敗する。 */
    @Override Map<String, String> readOnlyProperties() { return Map.of("open_mode", "1"); }

    /**
     * SQLITE_OPEN_READWRITE。ファイルがなければ、作らずに失敗する。
     * 途中で書き込みに切り替えると、ほかの書き込みとぶつかって失敗しやすいので、初めから書き込みとして始める。
     */
    @Override Map<String, String> writeProperties() { return Map.of("open_mode", "2", "transaction_mode", "IMMEDIATE"); }

    /** SQLiteは、頼まないと外部キーを確かめない。 */
    @Override Map<String, String> defaults() { return Map.of("foreign_keys", "true"); }

    @Override Change.Reversible reversible(Connection c) { return new Change.Reversible(true, true, true); }

    @Override long touchedRows(Connection c) throws SQLException { return Long.parseLong(one(c, "SELECT total_changes()")); }

    /** 残っている表の名前。書き込みのトランザクションの間は、ほかの人は何も変えられない。 */
    @Override Set<String> emptiedMark(Connection c, String kind) throws SQLException {
        return new TreeSet<>(list(c, "SELECT name FROM sqlite_schema WHERE type = 'table'"));
    }

    @Override List<Emptied.Table> emptiedTables(Connection c, Set<String> mark) throws SQLException {
        Set<String> gone = emptiedMark(c, "schema");
        gone.removeAll(mark);
        return gone.stream().map(name -> {
            String quoted = '"' + name.replace("\"", "\"\"") + '"';
            return new Emptied.Table(quoted, quoted);
        }).toList();
    }

    @Override boolean driverKeys(Connection c) { return false; }

    /** 分かるのは、最後に足した1行の番号だけ。 */
    @Override Map<String, Object> generatedKeys(Connection c, PreparedStatement s, long count) throws SQLException {
        String id = one(c, "SELECT last_insert_rowid()");
        if (count != 1 || "0".equals(id)) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("columns", List.of(Map.of("name", "rowid", "type", "INTEGER")));
        m.put("rows", new ArrayList<>(List.of(List.of(Values.number(id)))));
        return m;
    }

    @Override void beginReadOnly(Connection c) throws SQLException, Failure {
        if (!c.isReadOnly()) throw notReadOnly();
        // ファイルのほかに、一時的な表への書き込みも止める。
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA query_only = ON");
        }
        if (!"1".equals(one(c, "SELECT query_only FROM pragma_query_only"))) throw notReadOnly();
        c.setAutoCommit(false);
    }

    @Override boolean verifiesReadOnly() { return true; }

    @Override Map<String, Object> checkAccount(Connection c) { return account(true, List.of("DBのファイルを、読み取り専用で開いています")); }

    @Override boolean typedByValue() { return true; }

    @Override boolean hasRoutines() { return false; }

    @Override String onlySchema() { return "main"; }

    @Override boolean isSystemTable(String table) { return table.startsWith("sqlite_"); }
}
