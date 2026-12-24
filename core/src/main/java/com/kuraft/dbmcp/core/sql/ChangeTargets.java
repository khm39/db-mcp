package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.sql.SqlLexer.Token;
import com.kuraft.dbmcp.core.sql.SqlLexer.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 変更のSQLから、何が変わるかを先に調べるための部品を取り出す。判定ではなく補助なので、読めない書き方では null にする。
 *
 * @param matched 変わる行を読むSELECT。UPDATEとDELETEだけで作れる。
 * @param emptied TRUNCATEとDROPで中身が消える表の名前。書いてあるまま。消える表がなければ空、名前だけでは分からなければ null。
 */
public record ChangeTargets(MatchedRows matched, List<String> emptied) {
    /** parameters は、もとのSQLの何番目の ? を使うか（0から）。joined は、ほかの表と組み合わせていること。 */
    public record MatchedRows(String sql, List<Integer> parameters, boolean joined) {}

    private static final ChangeTargets NOTHING = new ChangeTargets(null, null);
    /** 並び順で変わる行が決まる書き方。SELECTで読んだ行と、変わる行が同じとは限らない。 */
    private static final Set<String> LIMITS = Set.of("LIMIT", "FETCH", "TOP", "CURRENT");

    /** 方言の読み方がいくつもあるときは、どの読み方でも同じになったものだけを返す。 */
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

        /** from から end までの、かっこの外にある最初の単語の位置。なければ end。 */
        private int find(int from, int end, Set<String> words) {
            for (int i = from; i < end; i++)
                if (t.get(i).depth() == 0 && t.get(i).type() == Type.WORD && words.contains(t.get(i).text())) return i;
            return end;
        }

        /** from から end の手前までの、もとのSQL。 */
        private String text(int from, int end) { return from >= end ? "" : sql.substring(t.get(from).start(), t.get(end - 1).end()); }

        // ---- 変わる行 ----

        private MatchedRows matched(int verb) {
            int end = find(verb, t.size(), Set.of("RETURNING"));
            if (find(verb, end, LIMITS) < end || labelsParameters()) return null;
            boolean update = t.get(verb).is("UPDATE");
            int target, targetEnd, others, othersEnd;
            int where = find(verb, end, Set.of("WHERE"));
            if (update) {
                target = is(verb + 1, "OR") ? verb + 3 : verb + 1; // SQLiteの UPDATE OR IGNORE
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
            // SETの中の ? だけを飛ばす。順番は変わらない。
            int number = 0;
            for (int i = 0; i < end; i++) {
                if (!t.get(i).symbol('?')) continue;
                if (i + 1 < t.size() && t.get(i + 1).symbol('?') && t.get(i + 1).start() == t.get(i).end()) {
                    i++; // ?? は、PostgreSQLの演算子の ? を表す
                    continue;
                }
                if (!update || i < targetEnd || i >= others) parameters.add(number);
                number++;
            }
            return new MatchedRows(b.toString(), parameters, joined);
        }

        /** ?1 や :id のように、番号や名前の付いたパラメータがあるか。書いた順に渡すとは限らないので、一部だけを抜き出せない。 */
        private boolean labelsParameters() {
            for (int i = 0; i < t.size(); i++) {
                if (t.get(i).type() == Type.WORD && sql.charAt(t.get(i).start()) == '$') return true;
                if (i + 1 == t.size() || t.get(i + 1).type() != Type.WORD || t.get(i + 1).start() != t.get(i).end()) continue;
                boolean cast = i > 0 && t.get(i - 1).symbol(':') && t.get(i - 1).end() == t.get(i).start(); // PostgreSQLの ::
                if (t.get(i).symbol('?') || t.get(i).symbol('@') || t.get(i).symbol(':') && !cast) return true;
            }
            return false;
        }

        /** UPDATE … SET … の後ろの FROM。IS DISTINCT FROM の FROM は違う。 */
        private int from(int set, int end) {
            int i = set;
            do i = find(i + 1, end, Set.of("FROM")); while (i < end && t.get(i - 1).is("DISTINCT"));
            return i;
        }

        private boolean oneTable(int from, int end) {
            for (int i = from; i < end; i++) if (t.get(i).symbol(',') || t.get(i).symbol('(') || t.get(i).is("JOIN")) return false;
            return true;
        }

        /** 別名か、スキーマを除いた表の名前。 */
        private String reference(int from, int end) {
            int last = end - 1;
            if (t.get(last).symbol('*')) last--;
            return text(last, last + 1);
        }

        // ---- 消える表 ----

        /** DROPの後ろの種類で決める。名前を書かずに表を消すものは、名前が分からない。 */
        private List<String> dropped() {
            if (t.size() < 2) return null;
            return switch (t.get(1).text()) {
                case "TABLE" -> names(is(2, "IF") && is(3, "EXISTS") ? 4 : 2);
                case "SCHEMA", "DATABASE" -> null;
                default -> List.of();
            };
        }

        /** カンマで並んだ名前。後ろの CASCADE などは除く。 */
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

        /** 名前と . が交互に並ぶ形か。 */
        private boolean name(int from, int end) {
            if ((end - from) % 2 == 0 || end <= from) return false;
            for (int i = from; i < end; i++)
                if ((i - from) % 2 == 1 ? !t.get(i).symbol('.') : t.get(i).type() == Type.SYMBOL) return false;
            return true;
        }
    }
}
