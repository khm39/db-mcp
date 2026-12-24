package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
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
