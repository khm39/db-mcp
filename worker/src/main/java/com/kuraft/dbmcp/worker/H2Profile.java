package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * H2には、読み取り専用のトランザクションがない。DBのファイルを直接開くときは、ファイルを読み取り専用で開く。
 * 普通に開くと、読むだけでもファイルの中身が変わる。サーバーを通すときは、アカウントの権限だけが頼りになる。
 */
final class H2Profile extends Profile {
    private static final String MODE = ";ACCESS_MODE_DATA=";
    private String options = "";
    private boolean ownFile;

    @Override void accept(String url) throws Failure {
        String u = url.toUpperCase(Locale.ROOT);
        if (u.startsWith("JDBC:H2:MEM:"))
            throw new Failure("CONNECTION_FAILED", "H2のメモリの中のDBは、ほかのプロセスからは見えません。ファイルか、サーバーの接続URLを使ってください");
        options = u.indexOf(';') < 0 ? "" : u.substring(u.indexOf(';'));
        ownFile = !u.startsWith("JDBC:H2:TCP:") && !u.startsWith("JDBC:H2:SSL:") && !options.contains(";AUTO_SERVER=TRUE");
        if (ownFile && options.contains(MODE) && !(options + ";").contains(MODE + "R;"))
            throw new Failure("CONNECTION_FAILED", "接続URLから ACCESS_MODE_DATA を外してください。読み取り用では、いつも読み取り専用で開きます");
    }

    /** 場所を間違えたときに、空のDBを作らない。 */
    @Override Map<String, String> defaults() { return options.contains(";IFEXISTS=") ? Map.of() : Map.of("IFEXISTS", "TRUE"); }

    @Override Map<String, String> readOnlyProperties() {
        Map<String, String> m = new HashMap<>();
        if (ownFile && !options.contains(MODE)) m.put("ACCESS_MODE_DATA", "r");
        return m;
    }

    /** 表定義の変更とTRUNCATEは、実行した時点で確定する。 */
    @Override Change.Reversible reversible(Connection c) { return new Change.Reversible(true, false, false); }

    @Override String lockRows() { return " FOR UPDATE"; }

    @Override String hint(SQLException e) {
        return ownFile && e.getErrorCode() == 90020 ? "。ほかのアプリがこのファイルを開いています。閉じるか、両方の接続URLに ;AUTO_SERVER=TRUE を付けてください" : "";
    }

    @Override void beginReadOnly(Connection c) throws SQLException, Failure {
        c.setAutoCommit(false);
        if (ownFile && !"TRUE".equalsIgnoreCase(one(c, "SELECT READONLY()"))) throw notReadOnly();
    }

    @Override boolean verifiesReadOnly() { return ownFile; }

    @Override Map<String, Object> checkAccount(Connection c) {
        String admin;
        try {
            admin = one(c, "SELECT IS_ADMIN FROM INFORMATION_SCHEMA.USERS WHERE USER_NAME = CURRENT_USER");
        } catch (SQLException e) {
            admin = null; // 古い版のサーバー
        }
        if ("TRUE".equalsIgnoreCase(admin))
            return account(false, List.of("管理者のアカウントです。" + (ownFile ? "DBのファイルは読み取り専用で開いているので変わりませんが、" : "DBに書き込めます。また、")
                    + "SQLの中の関数（FILE_WRITEなど）で、ほかのファイルを書いたり読んだりできます"));
        if (ownFile && admin != null) return account(true, List.of("DBのファイルを読み取り専用で開いていて、管理者のアカウントでもありません"));
        return account(null, List.of("サーバーを通すH2では、権限の一覧から確かめる方法がありません。db-mcp doctor <名前> --write-test で確かめてください"));
    }
}
