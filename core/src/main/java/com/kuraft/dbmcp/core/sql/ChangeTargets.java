package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.sql.SqlLexer.Token;
import com.kuraft.dbmcp.core.sql.SqlLexer.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Takes the parts out of a change that are needed to find out beforehand what it affects. This is an aid and not a decision, so forms it cannot read give null.
 *
 * @param matched the SELECT that reads the affected rows. Only for UPDATE and DELETE.
 * @param emptied the names of the tables that TRUNCATE or DROP empties, as written. Empty if there are none, null if the names alone do not tell.
 */
public record ChangeTargets(MatchedRows matched, List<String> emptied) {
    /** parameters says which ? of the original SQL to use (from 0). joined means that other tables are involved. */
    public record MatchedRows(String sql, List<Integer> parameters, boolean joined) {}

    private static final ChangeTargets NOTHING = new ChangeTargets(null, null);
    /** Forms where the order decides which rows change. The rows that a SELECT reads may not be the ones that change. */
    private static final Set<String> LIMITS = Set.of("LIMIT", "FETCH", "TOP", "CURRENT");

    /** If the dialect allows several readings, returns only what is the same in all of them. */
    public static ChangeTargets read(String sql, Dialect dialect) {
        ChangeTargets first = null;
        for (Reading reading : dialect.readings(sql)) {
            ChangeTargets one;
            try {
                one = new Reader(sql, SqlLexer.read(sql, reading)).read();
            } catch (SqlLexer.UnreadableException e) {
                return NOTHING;
            }
            if (first != null && !first.equals(one)) return NOTHING;
            first = one;
        }
        return first;
    }

    private static final class Reader {
        private final String sql;
        private final List<Token> t;

        Reader(String sql, List<Token> t) {
            this.sql = sql;
            this.t = t;
        }

        ChangeTargets read() {
            if (t.isEmpty()) return NOTHING;
            return switch (t.getFirst().text()) {
                case "UPDATE", "DELETE" -> new ChangeTargets(matched(0), List.of());
                case "WITH" -> {
                    int verb = find(1, t.size(), Set.of("UPDATE", "DELETE", "INSERT", "MERGE", "SELECT"));
                    boolean ours = verb < t.size() && (t.get(verb).is("UPDATE") || t.get(verb).is("DELETE"));
                    yield new ChangeTargets(ours ? matched(verb) : null, List.of());
                }
                case "TRUNCATE" -> new ChangeTargets(null, names(is(1, "TABLE") ? 2 : 1));
                case "DROP" -> new ChangeTargets(null, dropped());
                default -> new ChangeTargets(null, List.of());
            };
        }

        private boolean is(int i, String word) { return i < t.size() && t.get(i).is(word); }

        /** The position of the first of these words outside parentheses, between from and end. If there is none, end. */
        private int find(int from, int end, Set<String> words) {
            for (int i = from; i < end; i++)
                if (t.get(i).depth() == 0 && t.get(i).type() == Type.WORD && words.contains(t.get(i).text())) return i;
            return end;
        }

        /** The original SQL from from up to, but not including, end. */
        private String text(int from, int end) { return from >= end ? "" : sql.substring(t.get(from).start(), t.get(end - 1).end()); }

        // ---- Affected rows ----

        private MatchedRows matched(int verb) {
            int end = find(verb, t.size(), Set.of("RETURNING"));
            if (find(verb, end, LIMITS) < end || labelsParameters()) return null;
            boolean update = t.get(verb).is("UPDATE");
            int target, targetEnd, others, othersEnd;
            int where = find(verb, end, Set.of("WHERE"));
            if (update) {
                target = is(verb + 1, "OR") ? verb + 3 : verb + 1; // SQLite's UPDATE OR IGNORE
                targetEnd = find(target, end, Set.of("SET"));
                if (targetEnd == end) return null;
                others = from(targetEnd, where);
            } else {
                if (!is(verb + 1, "FROM")) return null;
                target = verb + 2;
                others = find(target, where, Set.of("USING"));
                targetEnd = others;
            }
            othersEnd = where;
            boolean joined = others < othersEnd;
            if (target >= targetEnd || !oneTable(target, targetEnd)) return null;

            List<Integer> parameters = new ArrayList<>();
            StringBuilder b = new StringBuilder(text(0, verb));
            b.append(b.isEmpty() ? "SELECT " : " SELECT ").append(joined ? reference(target, targetEnd) + ".*" : "*").append(" FROM ").append(text(target, targetEnd));
            if (joined) b.append(", ").append(text(others + 1, othersEnd));
            if (where < end) b.append(' ').append(text(where, end));
            // Skip only the ? inside SET. The order does not change.
            int number = 0;
            for (int i = 0; i < end; i++) {
                if (!t.get(i).symbol('?')) continue;
                if (i + 1 < t.size() && t.get(i + 1).symbol('?') && t.get(i + 1).start() == t.get(i).end()) {
                    i++; // ?? stands for ? in a PostgreSQL operator
                    continue;
                }
                if (!update || i < targetEnd || i >= others) parameters.add(number);
                number++;
            }
            return new MatchedRows(b.toString(), parameters, joined);
        }

        /** Whether there are numbered or named parameters, such as ?1 or :id. They may not be passed in the order written, so it is not possible to pick out some of them. */
        private boolean labelsParameters() {
            for (int i = 0; i < t.size(); i++) {
                if (t.get(i).type() == Type.WORD && sql.charAt(t.get(i).start()) == '$') return true;
                if (i + 1 == t.size() || t.get(i + 1).type() != Type.WORD || t.get(i + 1).start() != t.get(i).end()) continue;
                boolean cast = i > 0 && t.get(i - 1).symbol(':') && t.get(i - 1).end() == t.get(i).start(); // PostgreSQL's ::
                if (t.get(i).symbol('?') || t.get(i).symbol('@') || t.get(i).symbol(':') && !cast) return true;
            }
            return false;
        }

        /** The FROM after UPDATE … SET …. The FROM in IS DISTINCT FROM is not it. */
        private int from(int set, int end) {
            int i = set;
            do i = find(i + 1, end, Set.of("FROM")); while (i < end && t.get(i - 1).is("DISTINCT"));
            return i;
        }

        private boolean oneTable(int from, int end) {
            for (int i = from; i < end; i++) if (t.get(i).symbol(',') || t.get(i).symbol('(') || t.get(i).is("JOIN")) return false;
            return true;
        }

        /** The alias, or the name of the table without the schema. */
        private String reference(int from, int end) {
            int last = end - 1;
            if (t.get(last).symbol('*')) last--;
            return text(last, last + 1);
        }

        // ---- Emptied tables ----

        /** Decides by the kind after DROP. For anything that drops tables without naming them, the names are not known. */
        private List<String> dropped() {
            if (t.size() < 2) return null;
            return switch (t.get(1).text()) {
                case "TABLE" -> names(is(2, "IF") && is(3, "EXISTS") ? 4 : 2);
                case "SCHEMA", "DATABASE" -> null;
                default -> List.of();
            };
        }

        /** Names separated by commas, without what follows, such as CASCADE. */
        private List<String> names(int from) {
            List<String> r = new ArrayList<>();
            int end = find(from, t.size(), Set.of("CASCADE", "RESTRICT", "RESTART", "CONTINUE", "PURGE"));
            for (int start = from, i = from; i <= end; i++) {
                if (i < end && !t.get(i).symbol(',')) continue;
                if (!name(start, i)) return null;
                r.add(text(start, i));
                start = i + 1;
            }
            return List.copyOf(r);
        }

        /** Whether names and dots alternate. */
        private boolean name(int from, int end) {
            if ((end - from) % 2 == 0 || end <= from) return false;
            for (int i = from; i < end; i++)
                if ((i - from) % 2 == 1 ? !t.get(i).symbol('.') : t.get(i).type() == Type.SYMBOL) return false;
            return true;
        }
    }
}
