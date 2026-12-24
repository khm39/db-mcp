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

/** A database without accounts. Opening the file as read-only prevents writes. */
final class SqliteProfile extends Profile {
    private static final String PREFIX = "jdbc:sqlite:";

    @Override void accept(String url) throws Failure {
        String file = url.startsWith(PREFIX) ? url.substring(PREFIX.length()) : "";
        // Settings after ? can take priority over the read-only mode set below.
        if (file.contains("?")) throw new Failure("CONNECTION_FAILED", "A SQLite connection URL cannot have settings after ?. Put them in [properties]");
        // Path would fail on names with non-ASCII characters under some terminal encodings.
        if (!file.matches("(?s)(/|[A-Za-z]:[/\\\\]|\\\\\\\\).+")) throw new Failure("CONNECTION_FAILED", "A SQLite connection URL must have the full path of the database file, starting with / or similar, after jdbc:sqlite:");
    }

    /** SQLITE_OPEN_READONLY. If the file does not exist, this fails instead of creating it. */
    @Override Map<String, String> readOnlyProperties() { return Map.of("open_mode", "1"); }

    /**
     * SQLITE_OPEN_READWRITE. If the file does not exist, this fails instead of creating it.
     * Switching to writing halfway tends to fail by colliding with other writers, so the transaction starts as a write from the beginning.
     */
    @Override Map<String, String> writeProperties() { return Map.of("open_mode", "2", "transaction_mode", "IMMEDIATE"); }

    /** SQLite does not check foreign keys unless asked to. */
    @Override Map<String, String> defaults() { return Map.of("foreign_keys", "true"); }

    @Override Change.Reversible reversible(Connection c) { return new Change.Reversible(true, true, true); }

    @Override long touchedRows(Connection c) throws SQLException { return Long.parseLong(one(c, "SELECT total_changes()")); }

    /** The names of the remaining tables. During a write transaction, nobody else can change anything. */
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

    /** Only the key of the last inserted row is known. */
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
        // Also stops writes to temporary tables, not only to the file.
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA query_only = ON");
        }
        if (!"1".equals(one(c, "SELECT query_only FROM pragma_query_only"))) throw notReadOnly();
        c.setAutoCommit(false);
    }

    @Override boolean verifiesReadOnly() { return true; }

    @Override Map<String, Object> checkAccount(Connection c) { return account(true, List.of("The database file is opened as read-only")); }

    @Override boolean typedByValue() { return true; }

    @Override boolean hasRoutines() { return false; }

    @Override String onlySchema() { return "main"; }

    /** SQLite has no list of constraints. The CREATE statement in definition shows them. */
    @Override List<Map<String, Object>> checkConstraints(Connection c, String catalog, String schema, String table) { return null; }

    @Override String definition(Connection c, String catalog, String schema, String kind, String name) throws SQLException {
        return find(c, "SELECT sql FROM sqlite_schema WHERE type IN ('table', 'view') AND name = ?", name);
    }

    @Override boolean isSystemTable(String table) { return table.startsWith("sqlite_"); }
}
