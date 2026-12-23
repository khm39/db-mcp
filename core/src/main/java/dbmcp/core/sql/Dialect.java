package dbmcp.core.sql;

import dbmcp.core.sql.Reading.Backslash;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** SQLの読み方の決め方。はっきりしない点は、ありうる読み方をすべて返す。 */
public enum Dialect {
    /** 接続するたびに standard_conforming_strings を on にするので、読み方は1つに決まる。 */
    POSTGRESQL {
        @Override List<Reading> readings(String sql) {
            return List.of(new Reading(Backslash.NONE, false, false, true, true, false, true, false, false, true));
        }
    },
    /** \ の効き方は、サーバーの sql_mode で変わる。 */
    MYSQL {
        @Override List<Reading> readings(String sql) {
            List<Reading> r = new ArrayList<>();
            for (Backslash b : sql.indexOf('\\') < 0 ? new Backslash[] {Backslash.ALL_QUOTES} : Backslash.values())
                r.add(new Reading(b, true, true, false, false, false, false, false, true, false));
            return r;
        }
    },
    UNKNOWN {
        @Override List<Reading> readings(String sql) {
            // 書き方が出てこないものは、どちらに読んでも同じなので1通りにする。
            String upper = sql.toUpperCase(Locale.ROOT);
            boolean[] both = {false, true}, one = {false};
            Backslash[] backslashes = upper.indexOf('\\') < 0 ? new Backslash[] {Backslash.NONE} : Backslash.values();
            boolean[] dashes = upper.contains("--") ? both : one;
            boolean[] hashes = upper.contains("#") ? both : one;
            boolean[] nests = upper.indexOf("/*") != upper.lastIndexOf("/*") ? both : one;
            boolean[] dollars = upper.contains("$") ? both : one;
            boolean[] qs = upper.contains("Q'") ? both : one;
            boolean[] es = upper.contains("E'") && upper.contains("\\") ? both : one;
            boolean[] brackets = upper.contains("[") ? both : one;
            boolean[] backticks = upper.contains("`") ? both : one;
            boolean[] crs = upper.contains("\r") ? both : one;
            List<Reading> r = new ArrayList<>();
            for (Backslash b : backslashes) for (boolean dash : dashes) for (boolean hash : hashes) for (boolean nest : nests)
                for (boolean dollar : dollars) for (boolean q : qs) for (boolean e : es) for (boolean bracket : brackets)
                    for (boolean backtick : backticks) for (boolean cr : crs)
                        r.add(new Reading(b, dash, hash, nest, dollar, q, e, bracket, backtick, cr));
            return r;
        }
    };

    abstract List<Reading> readings(String sql);

    public static Dialect ofProfile(String profile) {
        return switch (profile) {
            case "postgresql" -> POSTGRESQL;
            case "mysql" -> MYSQL;
            default -> UNKNOWN;
        };
    }
}
