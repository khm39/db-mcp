package dbmcp.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** MySQLとMariaDB。 */
final class MysqlProfile extends Profile {
    private static final Set<String> READ_PRIVILEGES = Set.of("USAGE", "SELECT", "SHOW VIEW");

    @Override Map<String, String> defaults() {
        return Map.of(
                "tinyInt1isBit", "false", // tinyint(1) の 2 を true にしない
                "yearIsDateType", "false",
                "useInformationSchema", "true", // 表のコメントを取るため
                "netTimeoutForStreamingResults", "0", // 0以外だと、読み終えた後に別の文が流れて警告が消える
                "allowMultiQueries", "false",
                "allowLoadLocalInfile", "false");
    }

    @Override Map<String, String> prepareProperties() {
        // 初期値のままだと、列の情報を取るだけでドライバがSQLを実行する。DBの側で準備だけさせる。
        return Map.of("useServerPrepStmts", "true", "emulateUnsupportedPstmts", "false");
    }

    @Override void beginReadOnly(Connection c) throws SQLException, Failure {
        c.setReadOnly(true);
        c.setAutoCommit(false);
        String readOnly;
        try {
            readOnly = one(c, "SELECT @@session.transaction_read_only");
        } catch (SQLException e) {
            readOnly = one(c, "SELECT @@session.tx_read_only"); // 古いMariaDB
        }
        if (!"1".equals(readOnly)) throw notReadOnly();
        try (Statement s = c.createStatement()) {
            s.execute("START TRANSACTION READ ONLY");
        }
    }

    @Override boolean verifiesReadOnly() { return true; }

    /** 1行ずつ受け取る。初期値だと、結果を全部メモリに載せる。 */
    @Override void stream(PreparedStatement s) throws SQLException {
        try {
            s.setFetchSize(Integer.MIN_VALUE);
        } catch (SQLException e) {
            s.setFetchSize(50); // MariaDBのドライバ
        }
    }

    /** 1行ずつ受け取る読み方だと、ドライバの警告の欄には入らない。 */
    @Override List<String> warnings(Connection c, Statement executed) throws SQLException {
        List<String> r = new ArrayList<>();
        try (Statement s = c.createStatement()) {
            // 行数の上限が変わると、ドライバが先に別の文を流し、警告が消える。
            s.setMaxRows(executed.getMaxRows());
            try (ResultSet rs = s.executeQuery("SHOW WARNINGS LIMIT 10")) {
                while (rs.next()) r.add(rs.getString(2) + ": " + rs.getString(3));
            }
        }
        return r;
    }

    /** トランザクションのない種類の表が1つでもあれば、トリガーやビューを通して変わりうるので、取り消せないとみなす。 */
    @Override Change.Reversible reversible(Connection c) throws SQLException {
        String other = one(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_TYPE = 'BASE TABLE' AND COALESCE(ENGINE, '') NOT IN ('InnoDB', 'ndbcluster')"
                + " AND TABLE_SCHEMA NOT IN ('mysql', 'information_schema', 'performance_schema', 'sys')");
        return new Change.Reversible("0".equals(other), false, false);
    }

    @Override String rollbackProblem(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SHOW WARNINGS")) {
            while (r.next()) if (r.getInt(2) == 1196) return "取り消せない種類の表があり、変更の一部が残りました: " + r.getString(3);
        }
        return null;
    }

    @Override boolean usesCatalogOnly() { return true; }

    @Override boolean isSystemSchema(String catalog, String schema) {
        return catalog != null && Set.of("information_schema", "performance_schema", "mysql", "sys").contains(catalog.toLowerCase(Locale.ROOT));
    }

    @Override Map<String, Object> checkAccount(Connection c) throws SQLException {
        List<String> findings = new ArrayList<>();
        Set<String> roles = new LinkedHashSet<>();
        List<String> grants = list(c, "SHOW GRANTS");
        // ロールの中のロールも出てくるので、増えなくなるまで調べる。
        for (int before = -1; before != roles.size() && roles.size() <= 100; ) {
            before = roles.size();
            for (String g : grants) roles.addAll(roles(g));
            if (roles.size() > before)
                grants = list(c, "SHOW GRANTS FOR CURRENT_USER() USING " + String.join(", ", roles));
        }
        for (String grant : grants) {
            if (!roles(grant).isEmpty()) {
                if (grant.toUpperCase(Locale.ROOT).endsWith("WITH ADMIN OPTION")) findings.add("ロールをほかのアカウントに渡せます");
                continue;
            }
            String bad = tooStrong(grant);
            if (bad != null) findings.add("読み取り以外の権限があります: " + bad);
        }
        return account(findings.isEmpty(), findings.size() > 5 ? findings.subList(0, 5) : findings);
    }

    /** GRANT `r1`@`%`,`r2`@`%` TO … の形なら、ロールの名前。ほかの形なら空。 */
    static List<String> roles(String grant) {
        List<String> parts = split(grant);
        if (parts == null || parts.size() < 2 || !parts.get(0).startsWith("`")) return List.of();
        return parts.subList(0, parts.size() - 1);
    }

    /** 読み取りだけの権限なら null。読めない形は、強い権限として扱う。 */
    static String tooStrong(String grant) {
        if (grant.startsWith("REVOKE ")) return null; // 一部のスキーマから権限を外した印
        List<String> parts = split(grant);
        if (parts == null) return "読めない形の権限: " + (grant.length() > 80 ? grant.substring(0, 80) : grant);
        String target = parts.getLast();
        List<String> bad = new ArrayList<>();
        for (String p : parts.subList(0, parts.size() - 1))
            if (!READ_PRIVILEGES.contains(p.replaceFirst("\\s*\\(.*", "").toUpperCase(Locale.ROOT))) bad.add(p);
        if (target.toUpperCase(Locale.ROOT).contains("WITH GRANT OPTION")) bad.add("GRANT OPTION");
        if (bad.isEmpty()) return null;
        String on = target.replaceFirst("(?i)\\s+TO\\s+[`'].*", "");
        return String.join(", ", bad.size() > 3 ? bad.subList(0, 3) : bad) + (bad.size() > 3 ? " など" : "") + "（" + on + "）";
    }

    /** 引用符とかっこの外のカンマで分ける。最後の要素は ON または TO の後ろ。 */
    private static List<String> split(String grant) {
        if (!grant.startsWith("GRANT ")) return null;
        List<String> parts = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int start = 6;
        for (int i = 6; i < grant.length(); i++) {
            char ch = grant.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
            } else if (ch == '`' || ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
            } else if (depth == 0 && ch == ',') {
                parts.add(grant.substring(start, i).strip());
                start = i + 1;
            } else if (depth == 0 && (grant.startsWith(" ON ", i) || grant.startsWith(" TO ", i))) {
                parts.add(grant.substring(start, i).strip());
                parts.add(grant.substring(i + 4).strip());
                return parts;
            }
        }
        return null;
    }

    private static List<String> list(Connection c, String sql) throws SQLException {
        List<String> r = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) r.add(rs.getString(1));
        }
        return r;
    }
}
