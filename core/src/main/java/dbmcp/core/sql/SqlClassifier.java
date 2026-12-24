package dbmcp.core.sql;

import dbmcp.core.DbmcpException;
import dbmcp.core.ErrorCode;
import dbmcp.core.sql.SqlLexer.Token;
import dbmcp.core.sql.SqlLexer.Type;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * SQLの種類を決める。許可した形だけを通し、読み方がはっきりしないものは断る。
 * 早めに断るための仕組みで、守りの中心はDBの権限。
 */
public final class SqlClassifier {
    /** 引用符の外にこの単語があれば、読み取りとは認めない。 */
    static final List<String> NOT_READ = List.of("INSERT", "UPDATE", "DELETE", "MERGE", "INTO", "CREATE", "ALTER", "DROP", "TRUNCATE", "CALL");
    private static final Set<String> READ_STARTS = Set.of("SELECT", "WITH", "VALUES", "TABLE", "SHOW", "DESCRIBE", "DESC", "EXPLAIN");
    /** アカウントやサーバーの設定に触れるもの。 */
    private static final Set<String> SERVER_OBJECTS = Set.of("USER", "ROLE", "GROUP", "LOGIN", "SYSTEM", "INSTANCE", "SERVER", "SUBSCRIPTION", "PUBLICATION", "EXTENSION");

    /** H2の管理者が、SELECTの中からファイルを読み書きしたり、ほかのDBにつないだりできる関数。最後は、文字の番号で名前を書く形。 */
    private static final java.util.regex.Pattern H2_OUTSIDE = java.util.regex.Pattern.compile("(?i)FILE_WRITE|FILE_READ|CSVWRITE|CSVREAD|LINK_SCHEMA|U&\"");

    private SqlClassifier() {}

    private record Outcome(Set<SqlKind> kinds, ErrorCode error, String reason) {
        static Outcome of(SqlKind first, SqlKind... rest) { return new Outcome(EnumSet.of(first, rest), null, null); }
        static Outcome refuse(String reason) { return new Outcome(Set.of(), ErrorCode.UNCLASSIFIED, reason); }
        boolean sameAs(Outcome o) { return error == o.error && kinds.equals(o.kinds); }
    }

    public static Set<SqlKind> classify(String sql, Dialect dialect) throws DbmcpException {
        Outcome first = null;
        for (Reading reading : dialect.readings(sql)) {
            Outcome o = outcome(sql, reading);
            if (first == null) {
                first = o;
            } else if (!first.sameAs(o)) {
                throw new DbmcpException(ErrorCode.UNCLASSIFIED, "引用符やコメントの読み方がDBによって変わるため、種類を決められません。"
                        + "コメントを消し、文字列の値は queryParameters で渡してください");
            }
        }
        if (dialect == Dialect.H2 && H2_OUTSIDE.matcher(sql).find())
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "DBの外のファイルに触れる関数（FILE_WRITE、CSVREADなど）と、U&\" で始まる名前は扱いません");
        if (dialect == Dialect.SQLITE && first.error == ErrorCode.UNCLASSIFIED && sql.strip().toUpperCase(java.util.Locale.ROOT).startsWith("PRAGMA"))
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "PRAGMA は扱いません。SELECT * FROM pragma_table_info('表の名前') の形なら読めます");
        if (first.error != null) throw new DbmcpException(first.error, first.reason);
        return first.kinds;
    }

    private static Outcome outcome(String sql, Reading reading) {
        List<Token> t;
        try {
            t = SqlLexer.read(sql, reading);
        } catch (SqlLexer.UnreadableException e) {
            return Outcome.refuse(e.getMessage());
        }
        if (!t.isEmpty() && t.getLast().symbol(';')) t = t.subList(0, t.size() - 1);
        if (t.stream().anyMatch(x -> x.symbol(';')))
            return new Outcome(Set.of(), ErrorCode.MULTIPLE_STATEMENTS, "SQLが2文以上あります");
        int start = 0;
        while (start < t.size() && t.get(start).symbol('(')) start++;
        if (start == t.size() || t.get(start).type() != Type.WORD) return Outcome.refuse("SQLの始まりを読めません");
        String first = t.get(start).text();
        String second = start + 1 < t.size() ? t.get(start + 1).text() : "";
        return switch (first) {
            case "INSERT", "REPLACE", "MERGE" -> Outcome.of(SqlKind.CHANGE);
            case "UPDATE", "DELETE", "WITH" -> withChanges(t, first);
            case "TRUNCATE" -> Outcome.of(SqlKind.RISKY_CHANGE);
            case "CREATE", "ALTER", "DROP" -> SERVER_OBJECTS.contains(second)
                    ? Outcome.refuse("アカウントやサーバーの設定を変える文は扱いません") : Outcome.of(SqlKind.SCHEMA);
            default -> READ_STARTS.contains(first) ? read(t, start, first) : Outcome.refuse("扱わない文です: " + first);
        };
    }

    private static Outcome read(List<Token> t, int start, String first) {
        for (int i = start; i < t.size(); i++) {
            Token x = t.get(i);
            if (x.type() != Type.WORD) continue;
            boolean showCreate = first.equals("SHOW") && i == start + 1 && x.is("CREATE");
            if (NOT_READ.contains(x.text()) && !showCreate)
                return Outcome.refuse("読み取りのSQLに " + x.text() + " があるため、読み取りと認められません。列や表の名前なら、引用符で囲んでください");
            if (first.startsWith("EXPLAIN") || first.startsWith("DESC"))
                if (x.is("ANALYZE") || x.is("ANALYSE")) return Outcome.refuse("EXPLAIN ANALYZE は文を実際に実行するので使えません。ANALYZE を外してください");
        }
        return Outcome.of(SqlKind.READ);
    }

    /** UPDATEとDELETE、WITHで始まる文。中の変更をすべて数える。 */
    private static Outcome withChanges(List<Token> t, String first) {
        Set<SqlKind> kinds = EnumSet.noneOf(SqlKind.class);
        for (int i = 0; i < t.size(); i++) {
            Token x = t.get(i);
            if (x.type() != Type.WORD || !NOT_READ.contains(x.text())) continue;
            switch (x.text()) {
                case "INSERT", "MERGE" -> kinds.add(SqlKind.CHANGE);
                case "UPDATE", "DELETE" -> {
                    // ON CONFLICT DO UPDATE や MERGE の THEN DELETE は、その文の一部。
                    String before = i == 0 ? "" : t.get(i - 1).text();
                    boolean part = before.equals("DO") || before.equals("KEY") || before.equals("THEN");
                    if (before.equals("FOR")) return Outcome.refuse("行をロックする FOR UPDATE は扱いません");
                    kinds.add(part || hasWhere(t, i) ? SqlKind.CHANGE : SqlKind.RISKY_CHANGE);
                }
                case "INTO" -> {
                    if (i == 0 || !(t.get(i - 1).is("INSERT") || t.get(i - 1).is("MERGE") || t.get(i - 1).is("IGNORE")))
                        return Outcome.refuse("SELECT … INTO は扱いません");
                }
                default -> {
                    return Outcome.refuse("この文の中の " + x.text() + " は扱いません");
                }
            }
        }
        if (kinds.isEmpty()) return first.equals("WITH") ? Outcome.of(SqlKind.READ) : Outcome.refuse("種類が分かりません");
        return new Outcome(kinds, null, null);
    }

    /** 同じかっこの中で、後ろに WHERE があるか。 */
    private static boolean hasWhere(List<Token> t, int from) {
        int depth = t.get(from).depth();
        for (int i = from + 1; i < t.size() && t.get(i).depth() >= depth; i++)
            if (t.get(i).depth() == depth && t.get(i).is("WHERE")) return true;
        return false;
    }
}
