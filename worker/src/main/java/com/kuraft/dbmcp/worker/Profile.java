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

/** What differs between database products. Unknown products use generic. */
abstract class Profile {
    static Profile of(String name) throws Failure {
        return switch (String.valueOf(name)) {
            case "postgresql" -> new PostgresProfile();
            case "mysql" -> new MysqlProfile();
            case "sqlite" -> new SqliteProfile();
            case "h2" -> new H2Profile();
            case "generic" -> new GenericProfile();
            default -> throw new Failure("DRIVER_FAILED", "Unknown profile: " + name);
        };
    }

    /** Receives the connection URL. Fails if this product cannot use it in this form. */
    void accept(String url) throws Failure {}

    /** How to fix a failed connection, to be added to its message. */
    String hint(SQLException e) { return ""; }

    /** Settings that connections for reading always use. The connection's [properties] cannot change them. */
    Map<String, String> readOnlyProperties() { return Map.of(); }

    /** Settings that connections for writing always use. */
    Map<String, String> writeProperties() { return Map.of(); }

    /** Default connection settings. The connection's [properties] can override them. */
    Map<String, String> defaults() { return Map.of(); }

    /** Connection settings to add for checks that only prepare the SQL. */
    Map<String, String> prepareProperties() { return Map.of(); }

    /** Starts a read-only transaction. Fails if the product can verify this and the transaction is not read-only. */
    abstract void beginReadOnly(Connection c) throws SQLException, Failure;

    /** Whether a SELECT can verify that the transaction is read-only. */
    abstract boolean verifiesReadOnly();

    /** Keeps a large result from being loaded into memory at once. */
    void stream(PreparedStatement s) throws SQLException { s.setFetchSize(50); }

    /** The database's warnings about the statement that ran. */
    List<String> warnings(Connection c, Statement s) throws SQLException {
        List<String> r = new ArrayList<>();
        for (SQLWarning w = s.getWarnings(); w != null && r.size() < 10; w = w.getNextWarning()) r.add(message(w));
        return r;
    }

    String message(SQLWarning w) { return String.valueOf(w.getMessage()); }

    /** Checks whether the read account is unable to write. Returns verified and findings. */
    abstract Map<String, Object> checkAccount(Connection c) throws SQLException;

    boolean isSystemSchema(String catalog, String schema) {
        return "information_schema".equalsIgnoreCase(schema) || "information_schema".equalsIgnoreCase(catalog);
    }

    /** How schemas are told apart when describing tables. MySQL uses only the database name. */
    boolean usesCatalogOnly() { return false; }

    /** Prepares for writing. The caller has already decided how the transaction starts. */
    void beginWrite(Connection c) throws SQLException, Failure {}

    /** What can be rolled back. If the product does not tell, the result of doctor --write-test decides. */
    Change.Reversible reversible(Connection c) throws SQLException { return new Change.Reversible(null, false, false); }

    /** The number of rows changed in this transaction, including those changed by triggers and foreign keys. -1 if the product cannot count them. */
    long touchedRows(Connection c) throws SQLException { return -1; }

    /** The clause to add after a SELECT so that nobody else changes the rows before DB MCP does. */
    String lockRows() { return ""; }

    /**
     * Right after a TRUNCATE or DROP, marks which tables were emptied. After the rollback, pass the mark to emptiedTables.
     * If two runs give the same mark, they empty the same tables. Only for products that can roll these back.
     */
    Set<String> emptiedMark(Connection c, String kind) throws SQLException { throw new UnsupportedOperationException(); }

    /** After the rollback, finds the tables from the mark. Also keeps others from adding rows between the counting and the change. */
    List<Emptied.Table> emptiedTables(Connection c, Set<String> mark) throws SQLException { throw new UnsupportedOperationException(); }

    /** Checks early any constraints that are deferred until the commit. */
    void checkConstraints(Connection c) throws SQLException {}

    /** Describes anything that remained in spite of the rollback. */
    String rollbackProblem(Connection c) throws SQLException { return null; }

    /** Warnings for a write account that is too powerful. */
    List<String> checkWriteAccount(Connection c) throws SQLException { return List.of(); }

    /** Whether to ask the driver for generated keys when preparing the statement. */
    boolean driverKeys(Connection c) throws SQLException { return c.getMetaData().supportsGetGeneratedKeys(); }

    /** The generated keys, or null if they are not available. */
    Map<String, Object> generatedKeys(Connection c, PreparedStatement s, long count) throws SQLException {
        if (!driverKeys(c)) return null;
        try (ResultSet r = s.getGeneratedKeys()) {
            return Values.read(r, 1000, 200_000, 200, typedByValue());
        }
    }

    /** Whether the type belongs to each value rather than to the column. */
    boolean typedByValue() { return false; }

    /** Whether the product stores functions and procedures in the database. */
    boolean hasRoutines() { return true; }

    /** The name to show for a product that returns no schemas. */
    String onlySchema() { return null; }

    boolean isSystemTable(String table) { return false; }

    /** The CHECK constraints of a table, as maps of name, column if it applies to one, and definition. Null if definition already shows them. */
    List<Map<String, Object>> checkConstraints(Connection c, String catalog, String schema, String table) throws SQLException {
        // The views of the SQL standard.
        return rows(c, "SELECT k.CONSTRAINT_NAME AS \"name\", k.CHECK_CLAUSE AS \"definition\" FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS t"
                + " JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS k ON k.CONSTRAINT_SCHEMA = t.CONSTRAINT_SCHEMA AND k.CONSTRAINT_NAME = t.CONSTRAINT_NAME"
                + " WHERE t.CONSTRAINT_TYPE = 'CHECK' AND t.TABLE_SCHEMA = ? AND t.TABLE_NAME = ? ORDER BY 1", schema, table);
    }

    /** For each column of an enum type, the values that the type allows. */
    Map<String, List<String>> allowedValues(Connection c, String catalog, String schema, String table) throws SQLException { return Map.of(); }

    /** The SQL that a view runs. For products that keep it, also the statement that created a table. Null if there is none. */
    String definition(Connection c, String catalog, String schema, String kind, String name) throws SQLException {
        if (!kind.endsWith("VIEW")) return null;
        return available(find(c, "SELECT VIEW_DEFINITION FROM INFORMATION_SCHEMA.VIEWS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?", schema, name));
    }

    /** Products return nothing, rather than an error, for a definition that the account is not allowed to see. */
    static String available(String definition) throws SQLException {
        if (definition == null || definition.isBlank()) throw new SQLException("The definition is not visible");
        return definition;
    }

    /** verified is true if the account is known to be unable to write, false if it can, and null if the list of permissions does not tell. When it is true, findings holds the reason. */
    static Map<String, Object> account(Boolean verified, List<String> findings) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountReadOnly", verified);
        m.put("findings", findings);
        return m;
    }

    static Failure notReadOnly() {
        return new Failure("SQL_ERROR", "Nothing was run, because DB MCP could not verify that the transaction is read-only");
    }

    static List<String> list(Connection c, String sql) throws SQLException {
        List<String> r = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) r.add(rs.getString(1));
        }
        return r;
    }

    /** Fixed SQL with names as parameters. Leaves out columns that are null. */
    static List<Map<String, Object>> rows(Connection c, String sql, String... parameters) throws SQLException {
        List<Map<String, Object>> list = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) s.setString(i + 1, parameters[i]);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= r.getMetaData().getColumnCount(); i++)
                        if (r.getString(i) != null) m.put(r.getMetaData().getColumnLabel(i), r.getString(i));
                    list.add(m);
                }
            }
        }
        return list;
    }

    static String find(Connection c, String sql, String... parameters) throws SQLException {
        List<Map<String, Object>> rows = rows(c, sql, parameters);
        return rows.isEmpty() || rows.getFirst().isEmpty() ? null : (String) rows.getFirst().values().iterator().next();
    }

    /** Collects rows of a name and a value into lists of values by name. */
    static Map<String, List<String>> valuesByName(List<Map<String, Object>> rows) {
        Map<String, List<String>> r = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) r.computeIfAbsent((String) row.get("name"), k -> new ArrayList<>()).add((String) row.get("value"));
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
        // Some drivers do not support this, so ask for what is possible. The permissions in the database are the main protection against writes.
        try {
            c.setReadOnly(true);
        } catch (SQLException | AbstractMethodError ignored) {
            // The request was not possible. Continue anyway.
        }
        try {
            c.setAutoCommit(false);
        } catch (SQLException | AbstractMethodError ignored) {
            // A database without transactions.
        }
    }

    @Override boolean verifiesReadOnly() { return false; }

    @Override Map<String, Object> checkAccount(Connection c) {
        return account(null, List.of("For this product, the list of permissions cannot show this. Check with db-mcp doctor <name> --write-test"));
    }
}
