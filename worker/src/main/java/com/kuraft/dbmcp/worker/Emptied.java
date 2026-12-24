package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The tables that TRUNCATE or DROP empties, and their total number of rows. rows is null if they could not be counted. */
record Emptied(List<String> tables, Long rows) {
    static final Emptied UNKNOWN = new Emptied(null, null);

    /** from is the name as written in a FROM clause, or null if this connection cannot count the table. */
    record Table(String name, String from) {}

    /** This can take time, depending on the number and size of the tables. */
    static Emptied count(Session session, Connection c, List<Table> tables) throws SQLException, Failure {
        List<String> names = tables.stream().map(Table::name).toList();
        if (tables.stream().anyMatch(t -> t.from == null)) return new Emptied(names, null);
        long rows = 0;
        try (Statement s = c.createStatement()) {
            session.running(s);
            for (Table t : tables)
                try (ResultSet r = s.executeQuery("SELECT count(*) FROM " + t.from)) {
                    if (r.next()) rows += r.getLong(1);
                }
        }
        return new Emptied(names, rows);
    }

    /** Counts by the names written in the SQL alone, for products where the change cannot be tried first. names is null if the names are not known. */
    static Emptied countNamed(Session session, Connection c, List<?> names) throws SQLException, Failure {
        if (names == null) return UNKNOWN;
        List<Table> found = new ArrayList<>();
        for (Object name : names) {
            try {
                count(session, c, List.of(new Table(name.toString(), name + " WHERE 1 = 0")));
                found.add(new Table(name.toString(), name.toString()));
            } catch (SQLException e) {
                session.checkCancelled();
                // If the table does not exist, there are no rows to lose. The database reports that when the change runs.
                if (e.getSQLState() != null && Set.of("42S02", "42S03", "42S04").contains(e.getSQLState())) continue;
                found.add(new Table(name.toString(), null));
            }
        }
        return count(session, c, found);
    }
}
