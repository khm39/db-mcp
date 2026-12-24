package dbmcp.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class PostgresProfile extends Profile {
    /** 自分と、所属するすべてのロール。NOINHERITでも SET ROLE で使えるので、1つずつ調べる。 */
    private static final String ME = "WITH me AS (SELECT oid, rolname, rolsuper, rolcreaterole, rolcreatedb, rolreplication"
            + " FROM pg_catalog.pg_roles r WHERE pg_catalog.pg_has_role(current_user, r.oid, 'MEMBER')) ";
    private static final String USER_SCHEMA = "n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname !~ '^pg_(toast|temp)'";

    private static final String[][] CHECKS = {
        {"所属するロールに強い権限があります",
            "SELECT rolname || concat(CASE WHEN rolsuper THEN ' SUPERUSER' END, CASE WHEN rolcreaterole THEN ' CREATEROLE' END,"
            + " CASE WHEN rolcreatedb THEN ' CREATEDB' END, CASE WHEN rolreplication THEN ' REPLICATION' END)"
            + " FROM me WHERE rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication"},
        {"書き込める組み込みのロールに所属しています",
            "SELECT rolname FROM me WHERE rolname IN ('pg_write_all_data', 'pg_write_server_files', 'pg_execute_server_program',"
            + " 'pg_maintain', 'pg_create_subscription', 'pg_database_owner', 'pg_signal_backend')"},
        {"表に書き込めます",
            "SELECT n.nspname || '.' || c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
            + " WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f') AND " + USER_SCHEMA + " AND EXISTS (SELECT 1 FROM me WHERE"
            + " pg_catalog.has_table_privilege(me.oid, c.oid, 'INSERT, UPDATE, DELETE, TRUNCATE, TRIGGER')"
            + " OR pg_catalog.has_any_column_privilege(me.oid, c.oid, 'INSERT, UPDATE'))"},
        {"連番を進められます",
            // CASEで順を決めないと、連番でないものを調べて失敗することがある。
            "SELECT n.nspname || '.' || c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
            + " WHERE c.relkind = 'S' AND " + USER_SCHEMA + " AND EXISTS (SELECT 1 FROM me WHERE CASE WHEN c.relkind = 'S' THEN"
            + " pg_catalog.has_sequence_privilege(me.oid, c.oid, 'USAGE, UPDATE') ELSE false END)"},
        {"表などを所有しています",
            "SELECT n.nspname || '.' || c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
            + " WHERE " + USER_SCHEMA + " AND c.relowner IN (SELECT oid FROM me)"},
        {"関数を所有しています",
            "SELECT n.nspname || '.' || p.proname FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace"
            + " WHERE " + USER_SCHEMA + " AND p.proowner IN (SELECT oid FROM me)"},
        {"スキーマに表を作れます",
            "SELECT n.nspname FROM pg_catalog.pg_namespace n WHERE " + USER_SCHEMA + " AND (n.nspowner IN (SELECT oid FROM me)"
            + " OR EXISTS (SELECT 1 FROM me WHERE pg_catalog.has_schema_privilege(me.oid, n.oid, 'CREATE')))"},
        {"データベースにスキーマを作れます",
            "SELECT d.datname::text FROM pg_catalog.pg_database d WHERE d.datname = current_database() AND (d.datdba IN (SELECT oid FROM me)"
            + " OR EXISTS (SELECT 1 FROM me WHERE pg_catalog.has_database_privilege(me.oid, d.oid, 'CREATE')))"},
    };

    @Override Map<String, String> defaults() {
        // 文字列で渡した値の型を、DBに推測させる。
        return Map.of("stringtype", "unspecified", "ApplicationName", "dbmcp");
    }

    @Override void beginReadOnly(Connection c) throws SQLException, Failure {
        c.setReadOnly(true);
        c.setAutoCommit(false);
        // 文字列の中の \\ の読み方を、本体の判定とそろえる。
        one(c, "SELECT pg_catalog.set_config('standard_conforming_strings', 'on', false)");
        // SHOWではなくSELECTで確かめる。SELECTの後は SET TRANSACTION READ WRITE が拒否される。
        if (!"on".equals(one(c, "SELECT pg_catalog.current_setting('transaction_read_only')"))) throw notReadOnly();
    }

    @Override void beginWrite(Connection c) throws SQLException {
        one(c, "SELECT pg_catalog.set_config('standard_conforming_strings', 'on', false)");
    }

    @Override Change.Reversible reversible(Connection c) { return new Change.Reversible(true, true, true); }

    @Override long touchedRows(Connection c) throws SQLException {
        String n = one(c, "SELECT COALESCE(sum(n_tup_ins + n_tup_upd + n_tup_del), 0)::bigint FROM pg_catalog.pg_stat_xact_user_tables"
                + " WHERE pg_catalog.current_setting('track_counts') = 'on' HAVING pg_catalog.current_setting('track_counts') = 'on'");
        return n == null ? -1 : Long.parseLong(n);
    }

    @Override void checkConstraints(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("SET CONSTRAINTS ALL IMMEDIATE");
        }
    }

    /** ドライバは RETURNING * で表の全部の列を返すので、自動で付いた列だけを残す。 */
    @Override Map<String, Object> generatedKeys(Connection c, PreparedStatement s, long count) throws SQLException {
        List<Map<String, Object>> columns = new ArrayList<>();
        List<List<Object>> rows = new ArrayList<>();
        try (ResultSet r = s.getGeneratedKeys()) {
            var meta = r.getMetaData();
            List<Integer> auto = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                if (!meta.isAutoIncrement(i)) continue;
                auto.add(i);
                Map<String, Object> column = new LinkedHashMap<>();
                column.put("name", meta.getColumnLabel(i));
                column.put("type", meta.getColumnTypeName(i));
                columns.add(column);
            }
            while (!auto.isEmpty() && rows.size() < 1000 && r.next()) {
                List<Object> row = new ArrayList<>();
                for (int i : auto) row.add(Values.number(r.getString(i)));
                rows.add(row);
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("columns", columns);
        m.put("rows", rows);
        return m;
    }

    /** superuserなどは、データの変更に見えるSQLの中から、サーバーのファイルやコマンドにも触れる。 */
    @Override List<String> checkWriteAccount(Connection c) throws SQLException {
        List<String> r = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(ME + "SELECT rolname FROM me WHERE rolsuper OR rolname IN"
                + " ('pg_read_server_files', 'pg_write_server_files', 'pg_execute_server_program') ORDER BY 1 LIMIT 3")) {
            while (rs.next()) r.add("DBの外のファイルにも触れる強い権限があります: " + rs.getString(1));
        }
        return r;
    }

    @Override boolean verifiesReadOnly() { return true; }

    @Override boolean isSystemSchema(String catalog, String schema) {
        return schema != null && (schema.startsWith("pg_") || schema.equals("information_schema"));
    }

    @Override Map<String, Object> checkAccount(Connection c) throws SQLException {
        List<String> findings = new ArrayList<>();
        try (Statement s = c.createStatement()) {
            for (String[] check : CHECKS) {
                List<String> hits = new ArrayList<>();
                try (ResultSet r = s.executeQuery(ME + check[1] + " ORDER BY 1 LIMIT 4")) {
                    while (r.next()) hits.add(r.getString(1));
                }
                if (hits.isEmpty()) continue;
                boolean more = hits.size() > 3;
                findings.add(check[0] + ": " + String.join("、", more ? hits.subList(0, 3) : hits) + (more ? " など" : ""));
                // 強い権限があれば、残りはすべて当てはまる。
                if (check == CHECKS[0]) break;
            }
        }
        return account(findings.isEmpty(), findings);
    }
}
