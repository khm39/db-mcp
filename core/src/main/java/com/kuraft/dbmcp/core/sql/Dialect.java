package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.sql.Reading.Backslash;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** How to read the SQL. Where this is uncertain, returns all possible readings. */
public enum Dialect {
    /** There is only one reading, because standard_conforming_strings is turned on for every connection. */
    POSTGRESQL {
        @Override List<Reading> readings(String sql) {
            return List.of(new Reading(Backslash.NONE, false, false, true, true, false, true, false, false, true, false));
        }
    },
    SQLITE {
        @Override List<Reading> readings(String sql) {
            return List.of(new Reading(Backslash.NONE, false, false, false, false, false, false, true, true, false, false));
        }
    },
    /** How [ ] is read depends on MODE in the connection URL. For other details, both readings are tried, in case versions differ. */
    H2 {
        @Override List<Reading> readings(String sql) {
            boolean[] both = {false, true}, one = {false};
            List<Reading> r = new ArrayList<>();
            for (boolean nest : sql.indexOf("/*") != sql.lastIndexOf("/*") ? both : one) for (boolean dollar : sql.contains("$") ? both : one)
                for (boolean bracket : sql.contains("[") ? both : one) for (boolean cr : sql.contains("\r") ? both : one)
                    r.add(new Reading(Backslash.NONE, false, false, nest, dollar, false, false, bracket, true, cr, true));
            return r;
        }
    },
    /** The effect of \ depends on the server's sql_mode. */
    MYSQL {
        @Override List<Reading> readings(String sql) {
            List<Reading> r = new ArrayList<>();
            for (Backslash b : sql.indexOf('\\') < 0 ? new Backslash[] {Backslash.ALL_QUOTES} : Backslash.values())
                r.add(new Reading(b, true, true, false, false, false, false, false, true, false, false));
            return r;
        }
    },
    UNKNOWN {
        @Override List<Reading> readings(String sql) {
            // If a notation does not appear, both readings are the same, so use only one.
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
            boolean[] slashes = upper.contains("//") ? both : one;
            List<Reading> r = new ArrayList<>();
            for (Backslash b : backslashes) for (boolean dash : dashes) for (boolean hash : hashes) for (boolean nest : nests)
                for (boolean dollar : dollars) for (boolean q : qs) for (boolean e : es) for (boolean bracket : brackets)
                    for (boolean backtick : backticks) for (boolean cr : crs) for (boolean slash : slashes)
                        r.add(new Reading(b, dash, hash, nest, dollar, q, e, bracket, backtick, cr, slash));
            return r;
        }
    };

    abstract List<Reading> readings(String sql);

    public static Dialect ofProfile(String profile) {
        return switch (profile) {
            case "postgresql" -> POSTGRESQL;
            case "sqlite" -> SQLITE;
            case "h2" -> H2;
            case "mysql" -> MYSQL;
            default -> UNKNOWN;
        };
    }
}
