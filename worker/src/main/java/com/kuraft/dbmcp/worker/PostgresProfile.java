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
import java.util.TreeSet;

final class PostgresProfile extends Profile {
    /** The account and every role it belongs to. SET ROLE makes a role usable even with NOINHERIT, so each one is checked. */
    private static final String ME = "WITH me AS (SELECT oid, rolname, rolsuper, rolcreaterole, rolcreatedb, rolreplication"
            + " FROM pg_catalog.pg_roles r WHERE pg_catalog.pg_has_role(current_user, r.oid, 'MEMBER')) ";
    private static final String USER_SCHEMA = "n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname !~ '^pg_(toast|temp)'";

    private static final String[][] CHECKS = {
        {"It belongs to a role with strong permissions",
            "SELECT rolname || concat(CASE WHEN rolsuper THEN ' SUPERUSER' END, CASE WHEN rolcreaterole THEN ' CREATEROLE' END,"
            + " CASE WHEN rolcreatedb THEN ' CREATEDB' END, CASE WHEN rolreplication THEN ' REPLICATION' END)"
            + " FROM me WHERE rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication"},
        {"It belongs to a built-in role that can write",
            "SELECT rolname FROM me WHERE rolname IN ('pg_write_all_data', 'pg_write_server_files', 'pg_execute_server_program',"
            + " 'pg_maintain', 'pg_create_subscription', 'pg_database_owner', 'pg_signal_backend')"},
        {"It can write to tables",
            "SELECT n.nspname || '.' || c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
            + " WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f') AND " + USER_SCHEMA + " AND EXISTS (SELECT 1 FROM me WHERE"
            + " pg_catalog.has_table_privilege(me.oid, c.oid, 'INSERT, UPDATE, DELETE, TRUNCATE, TRIGGER')"
            + " OR pg_catalog.has_any_column_privilege(me.oid, c.oid, 'INSERT, UPDATE'))"},
        {"It can advance sequences",
            // Without CASE to fix the order, this can fail by checking something that is not a sequence.
            "SELECT n.nspname || '.' || c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
            + " WHERE c.relkind = 'S' AND " + USER_SCHEMA + " AND EXISTS (SELECT 1 FROM me WHERE CASE WHEN c.relkind = 'S' THEN"
            + " pg_catalog.has_sequence_privilege(me.oid, c.oid, 'USAGE, UPDATE') ELSE false END)"},
        {"It owns tables or similar objects",
            "SELECT n.nspname || '.' || c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
            + " WHERE " + USER_SCHEMA + " AND c.relowner IN (SELECT oid FROM me)"},
        {"It owns functions",
            "SELECT n.nspname || '.' || p.proname FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace"
            + " WHERE " + USER_SCHEMA + " AND p.proowner IN (SELECT oid FROM me)"},
        {"It can create tables in a schema",
            "SELECT n.nspname FROM pg_catalog.pg_namespace n WHERE " + USER_SCHEMA + " AND (n.nspowner IN (SELECT oid FROM me)"
            + " OR EXISTS (SELECT 1 FROM me WHERE pg_catalog.has_schema_privilege(me.oid, n.oid, 'CREATE')))"},
        {"It can create schemas in the database",
            "SELECT d.datname::text FROM pg_catalog.pg_database d WHERE d.datname = current_database() AND (d.datdba IN (SELECT oid FROM me)"
            + " OR EXISTS (SELECT 1 FROM me WHERE pg_catalog.has_database_privilege(me.oid, d.oid, 'CREATE')))"},
    };

    @Override Map<String, String> defaults() {
        // Lets the database infer the type of values passed as strings.
        return Map.of("stringtype", "unspecified", "ApplicationName", "db-mcp");
    }

    @Override void beginReadOnly(Connection c) throws SQLException, Failure {
        c.setReadOnly(true);
        c.setAutoCommit(false);
        // Makes the database read \\ in strings the same way as DB MCP's classification does.
        one(c, "SELECT pg_catalog.set_config('standard_conforming_strings', 'on', false)");
        // Check with SELECT, not SHOW. After a SELECT, SET TRANSACTION READ WRITE is refused.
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

    @Override String lockRows() { return " FOR UPDATE"; }

    /** TRUNCATE and DROP, including the tables that CASCADE reaches, lock tables so that nobody else can use them. Dropped tables are gone from the catalog. */
    @Override Set<String> emptiedMark(Connection c, String kind) throws SQLException {
        return new TreeSet<>(list(c, "SELECT DISTINCT l.relation::text FROM pg_catalog.pg_locks l LEFT JOIN pg_catalog.pg_class r ON r.oid = l.relation"
                + " WHERE l.pid = pg_catalog.pg_backend_pid() AND l.locktype = 'relation' AND l.granted AND l.mode = 'AccessExclusiveLock'"
                + " AND " + (kind.equals("truncate") ? "r.relkind IN ('r', 'f')" : "r.oid IS NULL")));
    }

    @Override List<Emptied.Table> emptiedTables(Connection c, Set<String> mark) throws SQLException {
        List<Emptied.Table> r = new ArrayList<>();
        if (mark.isEmpty()) return r;
        try (Statement s = c.createStatement(); Statement lock = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT c.oid::pg_catalog.regclass::text, c.relkind = 'r' AND pg_catalog.has_table_privilege(c.oid, 'SELECT')"
                        + " AND pg_catalog.has_schema_privilege(c.relnamespace, 'USAGE') AND NOT pg_catalog.row_security_active(c.oid)"
                        + " FROM pg_catalog.pg_class c WHERE c.oid IN (" + String.join(", ", mark) + ") AND c.relkind IN ('r', 'f') ORDER BY 1")) {
            while (rs.next()) {
                String name = rs.getString(1);
                boolean readable = rs.getBoolean(2);
                if (readable) lock.execute("LOCK TABLE ONLY " + name + " IN ACCESS EXCLUSIVE MODE");
                r.add(new Emptied.Table(name, readable ? "ONLY " + name : null));
            }
        }
        return r;
    }

    /** When CASCADE also drops two or more objects, their names are only in the DETAIL. The driver's classes are visible only at run time. */
    @Override String message(SQLWarning w) {
        try {
            Object server = w.getClass().getMethod("getServerErrorMessage").invoke(w);
            Object detail = server == null ? null : server.getClass().getMethod("getDetail").invoke(server);
            return super.message(w) + (detail == null ? "" : "\n" + detail);
        } catch (ReflectiveOperationException e) {
            return super.message(w);
        }
    }

    @Override void checkConstraints(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("SET CONSTRAINTS ALL IMMEDIATE");
        }
    }

    /** For RETURNING *, the driver returns every column of the table, so keep only the generated ones. */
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

    /** A superuser and similar roles can reach files and commands on the server from within SQL that looks like a data change. */
    @Override List<String> checkWriteAccount(Connection c) throws SQLException {
        List<String> r = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(ME + "SELECT rolname FROM me WHERE rolsuper OR rolname IN"
                + " ('pg_read_server_files', 'pg_write_server_files', 'pg_execute_server_program') ORDER BY 1 LIMIT 3")) {
            while (rs.next()) r.add("It has strong permissions that also reach files outside the database: " + rs.getString(1));
        }
        return r;
    }

    @Override boolean verifiesReadOnly() { return true; }

    private static final String TABLE = " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace AND n.nspname = ? AND c.relname = ?";
    /** Each column with its type, and the types behind it: what a domain is based on, and what an array holds. */
    private static final String TYPES = "WITH RECURSIVE t(num, name, type) AS (SELECT a.attnum, a.attname, a.atttypid FROM pg_catalog.pg_class c" + TABLE
            + " JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped"
            + " UNION ALL SELECT t.num, t.name, CASE WHEN y.typtype = 'd' THEN y.typbasetype ELSE y.typelem END FROM t JOIN pg_catalog.pg_type y ON y.oid = t.type"
            + " WHERE y.typtype = 'd' OR y.typcategory = 'A' AND y.typelem <> 0) ";

    @Override List<Map<String, Object>> checkConstraints(Connection c, String catalog, String schema, String table) throws SQLException {
        List<Map<String, Object>> r = rows(c, "SELECT k.conname AS name, pg_catalog.pg_get_constraintdef(k.oid, true) AS definition FROM pg_catalog.pg_class c" + TABLE
                + " JOIN pg_catalog.pg_constraint k ON k.conrelid = c.oid AND k.contype = 'c' ORDER BY 1", schema, table);
        // The constraints of a domain apply to every column of that type.
        r.addAll(rows(c, TYPES + "SELECT k.conname AS name, t.name AS column, pg_catalog.pg_get_constraintdef(k.oid, true) AS definition"
                + " FROM t JOIN pg_catalog.pg_constraint k ON k.contypid = t.type AND k.contype = 'c' ORDER BY t.num, 1", schema, table));
        return r;
    }

    @Override Map<String, List<String>> allowedValues(Connection c, String catalog, String schema, String table) throws SQLException {
        return valuesByName(rows(c, TYPES + "SELECT t.name AS name, e.enumlabel AS value FROM t JOIN pg_catalog.pg_enum e ON e.enumtypid = t.type ORDER BY t.num, e.enumsortorder",
                schema, table));
    }

    @Override String definition(Connection c, String catalog, String schema, String kind, String name) throws SQLException {
        if (!kind.endsWith("VIEW")) return null;
        return available(find(c, "SELECT pg_catalog.pg_get_viewdef(c.oid, true) FROM pg_catalog.pg_class c" + TABLE, schema, name));
    }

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
                findings.add(check[0] + ": " + String.join(", ", more ? hits.subList(0, 3) : hits) + (more ? " and more" : ""));
                // With strong permissions, all the other checks apply too.
                if (check == CHECKS[0]) break;
            }
        }
        return account(findings.isEmpty(), findings);
    }
}
