package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** MySQL and MariaDB. */
final class MysqlProfile extends Profile {
    private static final Set<String> READ_PRIVILEGES = Set.of("USAGE", "SELECT", "SHOW VIEW");
    private static final Pattern ESCAPED = Pattern.compile("''|\\\\.", Pattern.DOTALL);

    @Override Map<String, String> defaults() {
        return Map.of(
                "tinyInt1isBit", "false", // Keeps 2 in a tinyint(1) from becoming true
                "yearIsDateType", "false",
                "useInformationSchema", "true", // To get the comments of tables
                "netTimeoutForStreamingResults", "0", // With any other value, another statement runs after the reading and the warnings are lost
                "allowMultiQueries", "false",
                "allowLoadLocalInfile", "false");
    }

    @Override Map<String, String> prepareProperties() {
        // By default, the driver runs the SQL just to get information about the columns. Make the server only prepare it.
        return Map.of("useServerPrepStmts", "true", "emulateUnsupportedPstmts", "false");
    }

    @Override void beginReadOnly(Connection c) throws SQLException, Failure {
        c.setReadOnly(true);
        c.setAutoCommit(false);
        String readOnly;
        try {
            readOnly = one(c, "SELECT @@session.transaction_read_only");
        } catch (SQLException e) {
            readOnly = one(c, "SELECT @@session.tx_read_only"); // Old MariaDB
        }
        if (!"1".equals(readOnly)) throw notReadOnly();
        try (Statement s = c.createStatement()) {
            s.execute("START TRANSACTION READ ONLY");
        }
    }

    @Override boolean verifiesReadOnly() { return true; }

    /** Receives one row at a time. By default, the whole result is loaded into memory. */
    @Override void stream(PreparedStatement s) throws SQLException {
        try {
            s.setFetchSize(Integer.MIN_VALUE);
        } catch (SQLException e) {
            s.setFetchSize(50); // The MariaDB driver
        }
    }

    /** When rows are received one at a time, the driver does not report the warnings itself. */
    @Override List<String> warnings(Connection c, Statement executed) throws SQLException {
        List<String> r = new ArrayList<>();
        try (Statement s = c.createStatement()) {
            // If the row limit changes, the driver first runs another statement and the warnings are lost.
            s.setMaxRows(executed.getMaxRows());
            try (ResultSet rs = s.executeQuery("SHOW WARNINGS LIMIT 10")) {
                while (rs.next()) r.add(rs.getString(2) + ": " + rs.getString(3));
            }
        }
        return r;
    }

    /** If any table is of a kind without transactions, treats changes as impossible to roll back, because triggers and views could reach it. */
    @Override Change.Reversible reversible(Connection c) throws SQLException {
        String other = one(c, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_TYPE = 'BASE TABLE' AND COALESCE(ENGINE, '') NOT IN ('InnoDB', 'ndbcluster')"
                + " AND TABLE_SCHEMA NOT IN ('mysql', 'information_schema', 'performance_schema', 'sys')");
        return new Change.Reversible("0".equals(other), false, false);
    }

    @Override String rollbackProblem(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SHOW WARNINGS")) {
            while (r.next()) if (r.getInt(2) == 1196) return "Part of the change remains, because a table of a kind that cannot be rolled back is involved: " + r.getString(3);
        }
        return null;
    }

    @Override boolean usesCatalogOnly() { return true; }

    @Override boolean isSystemSchema(String catalog, String schema) {
        return catalog != null && Set.of("information_schema", "performance_schema", "mysql", "sys").contains(catalog.toLowerCase(Locale.ROOT));
    }

    @Override List<Map<String, Object>> checkConstraints(Connection c, String catalog, String schema, String table) throws SQLException {
        // MariaDB repeats the names of constraints in every table, but tells the table.
        if (one(c, "SELECT VERSION()").contains("MariaDB"))
            return rows(c, "SELECT CONSTRAINT_NAME AS name, CHECK_CLAUSE AS definition FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = ? AND TABLE_NAME = ? ORDER BY 1",
                    catalog, table);
        return rows(c, "SELECT k.CONSTRAINT_NAME AS name, CONCAT(k.CHECK_CLAUSE, IF(t.ENFORCED = 'NO', ' NOT ENFORCED', '')) AS definition FROM information_schema.TABLE_CONSTRAINTS t"
                + " JOIN information_schema.CHECK_CONSTRAINTS k ON k.CONSTRAINT_SCHEMA = t.CONSTRAINT_SCHEMA AND k.CONSTRAINT_NAME = t.CONSTRAINT_NAME"
                + " WHERE t.CONSTRAINT_TYPE = 'CHECK' AND t.TABLE_SCHEMA = ? AND t.TABLE_NAME = ? ORDER BY 1", catalog, table);
    }

    /** Includes SET, whose values can also be combined. */
    @Override Map<String, List<String>> allowedValues(Connection c, String catalog, String schema, String table) throws SQLException {
        Map<String, List<String>> r = new LinkedHashMap<>();
        for (Map<String, Object> column : rows(c, "SELECT COLUMN_NAME AS name, COLUMN_TYPE AS type FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND DATA_TYPE IN ('enum', 'set') ORDER BY ORDINAL_POSITION", catalog, table))
            r.put((String) column.get("name"), quoted((String) column.get("type")));
        return r;
    }

    /** The texts in quotes, as in enum('a','it''s'). The server also writes a backslash, a line break and NUL with a backslash. */
    static List<String> quoted(String type) {
        return Pattern.compile("'((?:[^']|'')*)'").matcher(type).results().map(m -> ESCAPED.matcher(m.group(1)).replaceAll(e -> Matcher.quoteReplacement(switch (e.group()) {
            case "''" -> "'";
            case "\\n" -> "\n";
            case "\\r" -> "\r";
            case "\\0" -> "\0";
            default -> e.group().substring(1);
        }))).toList();
    }

    @Override String definition(Connection c, String catalog, String schema, String kind, String name) throws SQLException {
        return super.definition(c, null, catalog, kind, name);
    }

    @Override Map<String, Object> checkAccount(Connection c) throws SQLException {
        List<String> findings = new ArrayList<>();
        Set<String> roles = new LinkedHashSet<>();
        List<String> grants = list(c, "SHOW GRANTS");
        // Roles can contain other roles, so repeat until no more appear.
        for (int before = -1; before != roles.size() && roles.size() <= 100; ) {
            before = roles.size();
            for (String g : grants) roles.addAll(roles(g));
            if (roles.size() > before)
                grants = list(c, "SHOW GRANTS FOR CURRENT_USER() USING " + String.join(", ", roles));
        }
        for (String grant : grants) {
            if (!roles(grant).isEmpty()) {
                if (grant.toUpperCase(Locale.ROOT).endsWith("WITH ADMIN OPTION")) findings.add("It can grant roles to other accounts");
                continue;
            }
            String bad = tooStrong(grant);
            if (bad != null) findings.add("It has permissions other than reading: " + bad);
        }
        return account(findings.isEmpty(), findings.size() > 5 ? findings.subList(0, 5) : findings);
    }

    /** The role names if the text has the form GRANT `r1`@`%`,`r2`@`%` TO …. Empty for any other form. */
    static List<String> roles(String grant) {
        List<String> parts = split(grant);
        if (parts == null || parts.size() < 2 || !parts.get(0).startsWith("`")) return List.of();
        return parts.subList(0, parts.size() - 1);
    }

    /** Null if the permissions only allow reading. A form that cannot be read counts as too strong. */
    static String tooStrong(String grant) {
        if (grant.startsWith("REVOKE ")) return null; // Permissions taken away for some schemas
        List<String> parts = split(grant);
        if (parts == null) return "a permission that DB MCP cannot read: " + (grant.length() > 80 ? grant.substring(0, 80) : grant);
        String target = parts.getLast();
        List<String> bad = new ArrayList<>();
        for (String p : parts.subList(0, parts.size() - 1))
            if (!READ_PRIVILEGES.contains(p.replaceFirst("\\s*\\(.*", "").toUpperCase(Locale.ROOT))) bad.add(p);
        if (target.toUpperCase(Locale.ROOT).contains("WITH GRANT OPTION")) bad.add("GRANT OPTION");
        if (bad.isEmpty()) return null;
        String on = target.replaceFirst("(?i)\\s+TO\\s+[`'].*", "");
        return String.join(", ", bad.size() > 3 ? bad.subList(0, 3) : bad) + (bad.size() > 3 ? " and more" : "") + " (" + on + ")";
    }

    /** Splits at commas outside quotes and parentheses. The last element is what follows ON or TO. */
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
}
