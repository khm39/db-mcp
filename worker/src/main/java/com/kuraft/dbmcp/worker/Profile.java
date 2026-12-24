package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** DBの製品ごとの違い。知らない製品は generic で扱う。 */
abstract class Profile {
    static Profile of(String name) throws Failure {
        return switch (String.valueOf(name)) {
            case "postgresql" -> new PostgresProfile();
            case "mysql" -> new MysqlProfile();
            case "sqlite" -> new SqliteProfile();
            case "h2" -> new H2Profile();
            case "generic" -> new GenericProfile();
            default -> throw new Failure("DRIVER_FAILED", "知らないprofileです: " + name);
        };
    }

    /** 接続URLを受け取る。この製品で使えない形なら失敗する。 */
    void accept(String url) throws Failure {}

    /** 接続の失敗に足す、直し方の説明。 */
    String hint(SQLException e) { return ""; }

    /** 読み取り用の接続で必ず使う設定。接続先の [properties] では変えられない。 */
    Map<String, String> readOnlyProperties() { return Map.of(); }

    /** 書き込み用の接続で必ず使う設定。 */
    Map<String, String> writeProperties() { return Map.of(); }

    /** 接続設定の初期値。接続先の [properties] で上書きできる。 */
    Map<String, String> defaults() { return Map.of(); }

    /** 準備だけの検査で足す接続設定。 */
    Map<String, String> prepareProperties() { return Map.of(); }

    /** 読み取り専用のトランザクションを始める。確かめられる製品で読み取り専用になっていなければ失敗する。 */
    abstract void beginReadOnly(Connection c) throws SQLException, Failure;

    /** 読み取り専用になったことを、SELECT文で確かめられるか。 */
    abstract boolean verifiesReadOnly();

    /** 大きな結果を一度にメモリへ載せないための設定。 */
    void stream(PreparedStatement s) throws SQLException { s.setFetchSize(50); }

    /** 実行した文についてのDBからの警告。 */
    List<String> warnings(Connection c, Statement s) throws SQLException {
        List<String> r = new ArrayList<>();
        for (SQLWarning w = s.getWarnings(); w != null && r.size() < 10; w = w.getNextWarning()) r.add(message(w));
        return r;
    }

    String message(SQLWarning w) { return String.valueOf(w.getMessage()); }

    /** 読み取り用アカウントで書き込めないかを調べる。verified と findings を返す。 */
    abstract Map<String, Object> checkAccount(Connection c) throws SQLException;

    boolean isSystemSchema(String catalog, String schema) {
        return "information_schema".equalsIgnoreCase(schema) || "information_schema".equalsIgnoreCase(catalog);
    }

    /** 表の説明を取るときに使うスキーマの分け方。MySQLはデータベース名だけを使う。 */
    boolean usesCatalogOnly() { return false; }

    /** 書き込みの前の準備。トランザクションの始め方は呼ぶ側が決めてある。 */
    void beginWrite(Connection c) throws SQLException, Failure {}

    /** 何を取り消せるか。分からない製品では、doctor --write-test の結果で決める。 */
    Change.Reversible reversible(Connection c) throws SQLException { return new Change.Reversible(null, false, false); }

    /** このトランザクションで変わった行の数。トリガーや外部キーの連動も含む。数えられない製品では -1。 */
    long touchedRows(Connection c) throws SQLException { return -1; }

    /** 読んだ行を、変えるまでほかの人に変えさせないためにSELECTの後ろに付ける句。 */
    String lockRows() { return ""; }

    /**
     * TRUNCATEかDROPを実行した直後に、どの表の中身が消えたかの印を取る。取り消した後で emptiedTables に渡す。
     * 2回実行して同じ印なら、同じ表が消える。取り消せる製品だけで使う。
     */
    Set<String> emptiedMark(Connection c, String kind) throws SQLException { throw new UnsupportedOperationException(); }

    /** 実行を取り消した後で、印から表を割り出す。数えてから消すまでの間に、ほかの人が行を足せないようにもする。 */
    List<Emptied.Table> emptiedTables(Connection c, Set<String> mark) throws SQLException { throw new UnsupportedOperationException(); }

    /** 確定のときまで後回しにされる制約を、先に調べる。 */
    void checkConstraints(Connection c) throws SQLException {}

    /** 取り消したのに残ったものがあれば、その説明。 */
    String rollbackProblem(Connection c) throws SQLException { return null; }

    /** 書き込み用アカウントが強すぎるときの注意。 */
    List<String> checkWriteAccount(Connection c) throws SQLException { return List.of(); }

    /** 自動で付いた番号を、準備のときにドライバへ頼むか。 */
    boolean driverKeys(Connection c) throws SQLException { return c.getMetaData().supportsGetGeneratedKeys(); }

    /** 自動で付いた番号。取れなければ null。 */
    Map<String, Object> generatedKeys(Connection c, PreparedStatement s, long count) throws SQLException {
        if (!driverKeys(c)) return null;
        try (ResultSet r = s.getGeneratedKeys()) {
            return Values.read(r, 1000, 200_000, 200, typedByValue());
        }
    }

    /** 列の型ではなく、値ごとに型が決まる製品か。 */
    boolean typedByValue() { return false; }

    /** 関数とプロシージャを、DBの中に持つ製品か。 */
    boolean hasRoutines() { return true; }

    /** スキーマを返さない製品で、代わりに見せる名前。 */
    String onlySchema() { return null; }

    boolean isSystemTable(String table) { return false; }

    /** verified は、書き込めないと分かれば true、書き込めるなら false、権限の一覧では分からなければ null。true のときの findings は、その理由。 */
    static Map<String, Object> account(Boolean verified, List<String> findings) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountReadOnly", verified);
        m.put("findings", findings);
        return m;
    }

    static Failure notReadOnly() {
        return new Failure("SQL_ERROR", "読み取り専用のトランザクションになったことを確かめられないので、実行していません");
    }

    static List<String> list(Connection c, String sql) throws SQLException {
        List<String> r = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) r.add(rs.getString(1));
        }
        return r;
    }

    static String one(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }
}

final class GenericProfile extends Profile {
    @Override void beginReadOnly(Connection c) throws SQLException {
        // 対応していないドライバもあるので、できる範囲で頼む。書き込みを防ぐ中心はDBの権限。
        try {
            c.setReadOnly(true);
        } catch (SQLException | AbstractMethodError ignored) {
            // 頼めないだけなので続ける。
        }
        try {
            c.setAutoCommit(false);
        } catch (SQLException | AbstractMethodError ignored) {
            // トランザクションのないDB。
        }
    }

    @Override boolean verifiesReadOnly() { return false; }

    @Override Map<String, Object> checkAccount(Connection c) {
        return account(null, List.of("この製品では、権限の一覧から確かめる方法がありません。db-mcp doctor <名前> --write-test で確かめてください"));
    }
}
