package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * H2 has no read-only transactions. When DB MCP opens the database file directly, it opens the file as read-only,
 * because opening it normally changes the file even if it is only read. Through a server, the account's permissions are the only protection.
 */
final class H2Profile extends Profile {
    private static final String MODE = ";ACCESS_MODE_DATA=";
    private String options = "";
    private boolean ownFile;

    @Override void accept(String url) throws Failure {
        String u = url.toUpperCase(Locale.ROOT);
        if (u.startsWith("JDBC:H2:MEM:"))
            throw new Failure("CONNECTION_FAILED", "An in-memory H2 database is not visible to other processes. Use a connection URL for a file or a server");
        options = u.indexOf(';') < 0 ? "" : u.substring(u.indexOf(';'));
        ownFile = !u.startsWith("JDBC:H2:TCP:") && !u.startsWith("JDBC:H2:SSL:") && !options.contains(";AUTO_SERVER=TRUE");
        if (ownFile && options.contains(MODE) && !(options + ";").contains(MODE + "R;"))
            throw new Failure("CONNECTION_FAILED", "Remove ACCESS_MODE_DATA from the connection URL. Connections for reading are always opened as read-only");
    }

    /** Avoids creating an empty database when the location is wrong. */
    @Override Map<String, String> defaults() { return options.contains(";IFEXISTS=") ? Map.of() : Map.of("IFEXISTS", "TRUE"); }

    @Override Map<String, String> readOnlyProperties() {
        Map<String, String> m = new HashMap<>();
        if (ownFile && !options.contains(MODE)) m.put("ACCESS_MODE_DATA", "r");
        return m;
    }

    /** Schema changes and TRUNCATE are committed as soon as they run. */
    @Override Change.Reversible reversible(Connection c) { return new Change.Reversible(true, false, false); }

    @Override String lockRows() { return " FOR UPDATE"; }

    @Override String hint(SQLException e) {
        return ownFile && e.getErrorCode() == 90020 ? ". Another application has this file open. Close it, or add ;AUTO_SERVER=TRUE to the connection URL in both" : "";
    }

    @Override void beginReadOnly(Connection c) throws SQLException, Failure {
        c.setAutoCommit(false);
        if (ownFile && !"TRUE".equalsIgnoreCase(one(c, "SELECT READONLY()"))) throw notReadOnly();
    }

    @Override boolean verifiesReadOnly() { return ownFile; }

    @Override List<Map<String, Object>> checkConstraints(Connection c, String catalog, String schema, String table) throws SQLException {
        List<Map<String, Object>> r = super.checkConstraints(c, catalog, schema, table);
        // The constraints of a domain apply to every column of that type.
        for (Map<String, Object> column : rows(c, "SELECT COLUMN_NAME AS \"name\", DOMAIN_SCHEMA AS \"schema\", DOMAIN_NAME AS \"domain\" FROM INFORMATION_SCHEMA.COLUMNS"
                + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND DOMAIN_NAME IS NOT NULL ORDER BY ORDINAL_POSITION", schema, table)) {
            // A domain can be based on another one, and then the constraints of both apply.
            for (String in = (String) column.get("schema"), domain = (String) column.get("domain"); domain != null; ) {
                for (Map<String, Object> check : rows(c, "SELECT k.CONSTRAINT_NAME AS \"name\", k.CHECK_CLAUSE AS \"definition\" FROM INFORMATION_SCHEMA.DOMAIN_CONSTRAINTS d"
                        + " JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS k ON k.CONSTRAINT_SCHEMA = d.CONSTRAINT_SCHEMA AND k.CONSTRAINT_NAME = d.CONSTRAINT_NAME"
                        + " WHERE d.DOMAIN_SCHEMA = ? AND d.DOMAIN_NAME = ? ORDER BY 1", in, domain)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", check.get("name"));
                    m.put("column", column.get("name"));
                    m.put("definition", check.get("definition"));
                    r.add(m);
                }
                List<Map<String, Object>> parent = rows(c, "SELECT PARENT_DOMAIN_SCHEMA AS \"schema\", PARENT_DOMAIN_NAME AS \"domain\" FROM INFORMATION_SCHEMA.DOMAINS"
                        + " WHERE DOMAIN_SCHEMA = ? AND DOMAIN_NAME = ?", in, domain);
                in = parent.isEmpty() ? null : (String) parent.getFirst().get("schema");
                domain = parent.isEmpty() ? null : (String) parent.getFirst().get("domain");
            }
        }
        return r;
    }

    @Override Map<String, List<String>> allowedValues(Connection c, String catalog, String schema, String table) throws SQLException {
        // An enum in an array has a trailing _ in its identifier.
        return valuesByName(rows(c, "SELECT o.COLUMN_NAME AS \"name\", e.VALUE_NAME AS \"value\" FROM INFORMATION_SCHEMA.COLUMNS o JOIN INFORMATION_SCHEMA.ENUM_VALUES e"
                + " ON e.OBJECT_SCHEMA = o.TABLE_SCHEMA AND e.OBJECT_NAME = o.TABLE_NAME AND e.OBJECT_TYPE = 'TABLE' AND TRIM(TRAILING '_' FROM e.ENUM_IDENTIFIER) = o.DTD_IDENTIFIER"
                + " WHERE o.TABLE_SCHEMA = ? AND o.TABLE_NAME = ? ORDER BY o.ORDINAL_POSITION, e.VALUE_ORDINAL", schema, table));
    }

    @Override Map<String, Object> checkAccount(Connection c) {
        String admin;
        try {
            admin = one(c, "SELECT IS_ADMIN FROM INFORMATION_SCHEMA.USERS WHERE USER_NAME = CURRENT_USER");
        } catch (SQLException e) {
            admin = null; // An old version of the server
        }
        if ("TRUE".equalsIgnoreCase(admin))
            return account(false, List.of("This is an administrator account. " + (ownFile ? "The database file does not change because it is opened as read-only, but " : "It can write to the database, and ")
                    + "functions in the SQL (such as FILE_WRITE) can write and read other files"));
        if (ownFile && admin != null) return account(true, List.of("The database file is opened as read-only, and this is not an administrator account"));
        return account(null, List.of("For H2 through a server, the list of permissions cannot show this. Check with db-mcp doctor <name> --write-test"));
    }
}
