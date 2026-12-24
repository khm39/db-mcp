package dbmcp.worker;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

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
