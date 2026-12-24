package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.sql.SqlLexer.Token;
import com.kuraft.dbmcp.core.sql.SqlLexer.Type;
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
    private static final Set<String> SERVER_OBJECTS = Set.of("USER", "ROLE", "GROUP", "LOGIN", "SYSTEM", "INSTANCE", "SERVER", "SUBSCRIPTION", "PUBLICATION", "EXTENSION",
            "DEFAULT", "OWNED", "ALL"); // ALTER DEFAULT PRIVILEGES、DROP OWNED BY、DROP ALL OBJECTS

    /** H2の管理者が、SELECTの中からファイルを読み書きしたり、ほかのDBにつないだりできる関数。最後は、文字の番号で名前を書く形。 */
    private static final java.util.regex.Pattern H2_OUTSIDE = java.util.regex.Pattern.compile("(?i)FILE_WRITE|FILE_READ|CSVWRITE|CSVREAD|LINK_SCHEMA|U&\"");

    private static final Set<String> H2_CODE = Set.of("ALIAS", "TRIGGER", "AGGREGATE", "LINKED");

    private SqlClassifier() {}

    /**
     * SQLの種類と、変更のときに要ること。
     * code は、H2ならJavaのコードを動かす定義。single は、変更が1つだけで、DBの返す件数がそのまま変わった件数になるもの。
     * drop は DROP で始まるもの。returning は RETURNING で行を返すもの。values は、値を並べて行を足すだけの INSERT。
     */
    public record Statement(Set<SqlKind> kinds, boolean truncate, boolean drop, boolean code, boolean single, boolean returning, boolean values) {}

    private record Outcome(Statement statement, ErrorCode error, String reason) {
        static Outcome refuse(String reason) { return new Outcome(null, ErrorCode.UNCLASSIFIED, reason); }
        boolean sameAs(Outcome o) { return error == o.error && java.util.Objects.equals(statement, o.statement); }
    }

    public static Set<SqlKind> classify(String sql, Dialect dialect) throws DbmcpException { return read(sql, dialect).kinds; }

    public static Statement read(String sql, Dialect dialect) throws DbmcpException {
        Outcome first = null;
        for (Reading reading : dialect.readings(sql)) {
            Outcome o = outcome(sql, reading, dialect);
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
        // H2は、これらの文の中のJavaのコードを、つないだプロセスの中で動かす。
        if (dialect == Dialect.H2 && first.statement.code)
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "Javaのコードを動かす文や、ほかのDBにつなぐ文（CREATE ALIAS、CREATE TRIGGER、CREATE LINKED TABLEなど）は扱いません");
        return first.statement;
    }

    private static Outcome outcome(String sql, Reading reading, Dialect dialect) {
        List<Token> t;
        try {
            t = SqlLexer.read(sql, reading);
        } catch (SqlLexer.UnreadableException e) {
            return Outcome.refuse(e.getMessage());
        }
        if (t.stream().anyMatch(x -> x.symbol(';')))
            return new Outcome(null, ErrorCode.MULTIPLE_STATEMENTS, "SQLが2文以上あります");
        int start = 0;
        while (start < t.size() && t.get(start).symbol('(')) start++;
        if (start == t.size() || t.get(start).type() != Type.WORD) return Outcome.refuse("SQLの始まりを読めません");
        if (dialect == Dialect.UNKNOWN) {
            String hidden = WithoutSemicolon.second(t, start);
            if (hidden != null)
                return Outcome.refuse("SQLの途中の " + hidden + " から別の文が始まると読むDBがあるので、扱いません。列や表の名前なら、引用符で囲んでください");
        }
        String first = t.get(start).text();
        String second = start + 1 < t.size() ? t.get(start + 1).text() : "";
        return switch (first) {
            // 同じ番号の行を、件数に数えずに消すことがある。
            case "REPLACE" -> outcome(t, start, SqlKind.RISKY_CHANGE);
            case "INSERT" -> outcome(t, start, second.equals("OR") && start + 2 < t.size() && t.get(start + 2).is("REPLACE") ? SqlKind.RISKY_CHANGE : SqlKind.CHANGE);
            case "MERGE" -> outcome(t, start, SqlKind.CHANGE);
            case "UPDATE", "DELETE", "WITH" -> withChanges(t, start, first);
            case "TRUNCATE" -> outcome(t, start, SqlKind.RISKY_CHANGE);
            case "CREATE", "ALTER", "DROP" -> SERVER_OBJECTS.contains(second)
                    ? Outcome.refuse("アカウントやサーバーの設定を変える文は扱いません") : outcome(t, start, SqlKind.SCHEMA);
            default -> READ_STARTS.contains(first) ? read(t, start, first) : Outcome.refuse("扱わない文です: " + first);
        };
    }

    private static Outcome outcome(List<Token> t, int start, SqlKind kind) { return outcome(t, start, EnumSet.of(kind)); }

    private static Outcome outcome(List<Token> t, int start, Set<SqlKind> kinds) {
        // 読み取りでは、ほかの項目を使わない。方言による読み方の小さな違いで断らないように、そろえる。
        if (kinds.equals(Set.of(SqlKind.READ))) return new Outcome(new Statement(kinds, false, false, false, false, false, false), null, null);
        String first = t.get(start).text();
        boolean code = kinds.contains(SqlKind.SCHEMA) && t.subList(start, Math.min(start + 6, t.size())).stream().anyMatch(x -> x.type() == Type.WORD && H2_CODE.contains(x.text()));
        int changes = 0;
        boolean top = true;
        for (int i = 0; i < t.size(); i++) {
            Token x = t.get(i);
            boolean verb = x.is("INSERT") || x.is("UPDATE") || x.is("DELETE") || x.is("MERGE") || i == start && x.is("REPLACE");
            if (!verb || partOfAnother(t, i)) continue;
            changes++;
            top &= x.depth() == t.get(start).depth();
        }
        boolean insert = first.equals("INSERT");
        return new Outcome(new Statement(kinds, first.equals("TRUNCATE"), first.equals("DROP"), code, changes == 1 && top, has(t, "RETURNING"),
                insert && has(t, "VALUES") && !has(t, "SELECT") && !has(t, "TABLE") && !has(t, "WITH")), null, null);
    }

    private static boolean has(List<Token> t, String word) { return t.stream().anyMatch(x -> x.is(word)); }

    /** ON CONFLICT DO UPDATE、MERGE の THEN DELETE、FOR UPDATE は、別の文の一部。 */
    private static boolean partOfAnother(List<Token> t, int i) {
        return i > 0 && Set.of("DO", "KEY", "THEN", "FOR").contains(t.get(i - 1).text());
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
        return outcome(t, start, SqlKind.READ);
    }

    /** UPDATEとDELETE、WITHで始まる文。中の変更をすべて数える。 */
    private static Outcome withChanges(List<Token> t, int start, String first) {
        Set<SqlKind> kinds = EnumSet.noneOf(SqlKind.class);
        for (int i = 0; i < t.size(); i++) {
            Token x = t.get(i);
            if (x.type() != Type.WORD || !NOT_READ.contains(x.text())) continue;
            switch (x.text()) {
                case "INSERT", "MERGE" -> kinds.add(i + 2 < t.size() && t.get(i + 1).is("OR") && t.get(i + 2).is("REPLACE") ? SqlKind.RISKY_CHANGE : SqlKind.CHANGE);
                case "UPDATE", "DELETE" -> {
                    if (i > 0 && t.get(i - 1).is("FOR")) return Outcome.refuse("行をロックする FOR UPDATE は扱いません");
                    boolean replaces = i + 2 < t.size() && t.get(i + 1).is("OR") && t.get(i + 2).is("REPLACE");
                    kinds.add(partOfAnother(t, i) || hasWhere(t, i) && !replaces ? SqlKind.CHANGE : SqlKind.RISKY_CHANGE);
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
        if (kinds.isEmpty()) return first.equals("WITH") ? outcome(t, start, SqlKind.READ) : Outcome.refuse("種類が分かりません");
        return outcome(t, start, kinds);
    }

    /** 同じかっこの中で、後ろに WHERE があるか。 */
    private static boolean hasWhere(List<Token> t, int from) {
        int depth = t.get(from).depth();
        for (int i = from + 1; i < t.size() && t.get(i).depth() >= depth; i++)
            if (t.get(i).depth() == depth && t.get(i).is("WHERE")) return true;
        return false;
    }
}
