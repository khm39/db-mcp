package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** TRUNCATEとDROPで中身が消える表と、その行数の合計。rows は、数えられなければ null。 */
record Emptied(List<String> tables, Long rows) {
    static final Emptied UNKNOWN = new Emptied(null, null);

    /** from は、FROM句に書く形の名前。この接続では数えられない表なら null。 */
    record Table(String name, String from) {}

    /** 表の数や大きさによっては、時間がかかる。 */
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

    /** SQLに書いてある名前だけを頼りに数える。実行してみることができない製品で使う。names は、名前が分からなければ null。 */
    static Emptied countNamed(Session session, Connection c, List<?> names) throws SQLException, Failure {
        if (names == null) return UNKNOWN;
        List<Table> found = new ArrayList<>();
        for (Object name : names) {
            try {
                count(session, c, List.of(new Table(name.toString(), name + " WHERE 1 = 0")));
                found.add(new Table(name.toString(), name.toString()));
            } catch (SQLException e) {
                session.checkCancelled();
                // 表がなければ、消える行もない。ないことは、実行したときにDBが知らせる。
                if (e.getSQLState() != null && Set.of("42S02", "42S03", "42S04").contains(e.getSQLState())) continue;
                found.add(new Table(name.toString(), null));
            }
        }
        return count(session, c, found);
    }
}
