package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 使い捨ての表で、書き込みの拒否、取り消し、準備だけの検査を試す。 */
final class WriteTest {
    private WriteTest() {}

    static Map<String, Object> run(Connection c, String step, String table) throws SQLException, Failure {
        Map<String, Object> r = new LinkedHashMap<>();
        c.setAutoCommit(true);
        switch (step) {
            case "create" -> {
                update(c, "CREATE TABLE " + table + " (id INTEGER)");
                update(c, "INSERT INTO " + table + " VALUES (1)");
                r.put("rows", count(c, table));
            }
            case "visible" -> r.put("rows", count(c, table));
            // 書き込めてはいけないアカウントで、表への変更と、表を作ることを試す。
            case "refused" -> {
                r.put("insert", attempt(c, "INSERT INTO " + table + " VALUES (2)"));
                r.put("update", attempt(c, "UPDATE " + table + " SET id = 3"));
                r.put("delete", attempt(c, "DELETE FROM " + table));
                String create = attempt(c, "CREATE TABLE " + table + "x (id INTEGER)");
                if (create == null) attempt(c, "DROP TABLE " + table + "x");
                r.put("create", create);
            }
            // 使い捨ての表のほかに、権限を直接もらっている表がないか。調べられない製品では null。
            case "privileges" -> r.put("writable", writable(c));
            case "rollback" -> {
                c.setAutoCommit(false);
                update(c, "INSERT INTO " + table + " VALUES (4)");
                c.rollback();
                c.setAutoCommit(true);
                r.put("rows", count(c, table));
            }
            case "prepare" -> {
                try (PreparedStatement s = c.prepareStatement("INSERT INTO " + table + " VALUES (5)")) {
                    s.getMetaData();
                    try {
                        s.getParameterMetaData();
                    } catch (SQLException ignored) {
                        // 情報を返せないだけなら、試験は続けられる。
                    }
                }
                r.put("rows", count(c, table));
                r.put("badColumn", prepareError(c, "SELECT db_mcp_no_such_column FROM " + table));
            }
            case "drop" -> update(c, "DROP TABLE " + table);
            default -> throw new Failure("DRIVER_FAILED", "知らない手順です: " + step);
        }
        return r;
    }

    private static List<String> writable(Connection c) {
        List<String> found = new ArrayList<>();
        try {
            String user = c.getMetaData().getUserName();
            user = user == null ? "" : user.replaceFirst("@.*", "");
            try (ResultSet p = c.getMetaData().getTablePrivileges(null, null, "%")) {
                while (p.next()) {
                    String table = p.getString("TABLE_NAME"), grantee = p.getString("GRANTEE"), privilege = p.getString("PRIVILEGE");
                    if (grantee == null || privilege == null || !(grantee.equalsIgnoreCase(user) || grantee.equalsIgnoreCase("PUBLIC"))) continue;
                    if (!Set.of("INSERT", "UPDATE", "DELETE", "ALTER").contains(privilege.toUpperCase(Locale.ROOT))) continue;
                    if (!found.contains(table) && found.size() < 5) found.add(table);
                }
            }
            return found;
        } catch (SQLException | RuntimeException | AbstractMethodError e) {
            return null;
        }
    }

    private static void update(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }

    /** 拒否されたらその理由、通ってしまったら null。 */
    private static String attempt(Connection c, String sql) {
        try {
            update(c, sql);
            return null;
        } catch (SQLException e) {
            return String.valueOf(e.getMessage());
        }
    }

    private static String prepareError(Connection c, String sql) {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.getMetaData();
            return null;
        } catch (SQLException e) {
            return String.valueOf(e.getMessage());
        }
    }

    private static int count(Connection c, String table) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            r.next();
            return r.getInt(1);
        }
    }
}
