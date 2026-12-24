package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.sql.SqlLexer.Token;
import com.kuraft.dbmcp.core.sql.SqlLexer.Type;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Decides the kind of an SQL statement. Lets only allowed forms through, and refuses anything whose reading is uncertain.
 * This is for refusing early. The main protection is the permissions in the database.
 */
public final class SqlClassifier {
    /** If one of these words appears outside quotes, the statement is not accepted as a read. */
    static final List<String> NOT_READ = List.of("INSERT", "UPDATE", "DELETE", "MERGE", "INTO", "CREATE", "ALTER", "DROP", "TRUNCATE", "CALL");
    private static final Set<String> READ_STARTS = Set.of("SELECT", "WITH", "VALUES", "TABLE", "SHOW", "DESCRIBE", "DESC", "EXPLAIN");
    /** Things that affect accounts or the server's settings. */
    private static final Set<String> SERVER_OBJECTS = Set.of("USER", "ROLE", "GROUP", "LOGIN", "SYSTEM", "INSTANCE", "SERVER", "SUBSCRIPTION", "PUBLICATION", "EXTENSION",
            "DEFAULT", "OWNED", "ALL"); // ALTER DEFAULT PRIVILEGES, DROP OWNED BY, DROP ALL OBJECTS

    /** Functions that let an H2 administrator read and write files or connect to other databases from within a SELECT. The last one is the form that writes names with character codes. */
    private static final java.util.regex.Pattern H2_OUTSIDE = java.util.regex.Pattern.compile("(?i)FILE_WRITE|FILE_READ|CSVWRITE|CSVREAD|LINK_SCHEMA|U&\"");

    private static final Set<String> H2_CODE = Set.of("ALIAS", "TRIGGER", "AGGREGATE", "LINKED");

    private SqlClassifier() {}

    /**
     * The kinds of the SQL and what matters for a change.
     * code is a definition that runs Java code on H2. single means that there is only one change, so the count from the database is the number of changed rows.
     * drop means that it starts with DROP. returning means that it returns rows with RETURNING. values is an INSERT that only adds rows from a list of values.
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
                throw new DbmcpException(ErrorCode.UNCLASSIFIED, "The kind of this SQL is uncertain, because databases read its quotes or comments differently. "
                        + "Remove the comments and pass string values with queryParameters");
            }
        }
        if (dialect == Dialect.H2 && H2_OUTSIDE.matcher(sql).find())
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "Functions that reach files outside the database (such as FILE_WRITE and CSVREAD) and names that start with U&\" are not supported");
        if (dialect == Dialect.SQLITE && first.error == ErrorCode.UNCLASSIFIED && sql.strip().toUpperCase(java.util.Locale.ROOT).startsWith("PRAGMA"))
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "PRAGMA is not supported. You can read with the form SELECT * FROM pragma_table_info('table_name')");
        if (first.error != null) throw new DbmcpException(first.error, first.reason);
        // H2 runs the Java code in these statements inside the process that is connected.
        if (dialect == Dialect.H2 && first.statement.code)
            throw new DbmcpException(ErrorCode.UNCLASSIFIED, "Statements that run Java code or connect to other databases (such as CREATE ALIAS, CREATE TRIGGER and CREATE LINKED TABLE) are not supported");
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
            return new Outcome(null, ErrorCode.MULTIPLE_STATEMENTS, "There are two or more SQL statements");
        int start = 0;
        while (start < t.size() && t.get(start).symbol('(')) start++;
        if (start == t.size() || t.get(start).type() != Type.WORD) return Outcome.refuse("The start of the SQL cannot be read");
        if (dialect == Dialect.UNKNOWN) {
            String hidden = WithoutSemicolon.second(t, start);
            if (hidden != null)
                return Outcome.refuse("Some databases would read " + hidden + " in the middle of this SQL as the start of another statement, so it is not supported. If it is the name of a column or table, quote it");
        }
        String first = t.get(start).text();
        String second = start + 1 < t.size() ? t.get(start + 1).text() : "";
        return switch (first) {
            // It can delete rows with the same key without counting them.
            case "REPLACE" -> outcome(t, start, SqlKind.RISKY_CHANGE);
            case "INSERT" -> outcome(t, start, second.equals("OR") && start + 2 < t.size() && t.get(start + 2).is("REPLACE") ? SqlKind.RISKY_CHANGE : SqlKind.CHANGE);
            case "MERGE" -> outcome(t, start, SqlKind.CHANGE);
            case "UPDATE", "DELETE", "WITH" -> withChanges(t, start, first);
            case "TRUNCATE" -> outcome(t, start, SqlKind.RISKY_CHANGE);
            case "CREATE", "ALTER", "DROP" -> SERVER_OBJECTS.contains(second)
                    ? Outcome.refuse("Statements that change accounts or the server's settings are not supported") : outcome(t, start, SqlKind.SCHEMA);
            default -> READ_STARTS.contains(first) ? read(t, start, first) : Outcome.refuse("This statement is not supported: " + first);
        };
    }

    private static Outcome outcome(List<Token> t, int start, SqlKind kind) { return outcome(t, start, EnumSet.of(kind)); }

    private static Outcome outcome(List<Token> t, int start, Set<SqlKind> kinds) {
        // For reads, the other items are not used. Keep them the same so that small differences between the readings do not cause a refusal.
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

    /** ON CONFLICT DO UPDATE, THEN DELETE in MERGE, and FOR UPDATE are part of another statement. */
    private static boolean partOfAnother(List<Token> t, int i) {
        return i > 0 && Set.of("DO", "KEY", "THEN", "FOR").contains(t.get(i - 1).text());
    }

    private static Outcome read(List<Token> t, int start, String first) {
        for (int i = start; i < t.size(); i++) {
            Token x = t.get(i);
            if (x.type() != Type.WORD) continue;
            boolean showCreate = first.equals("SHOW") && i == start + 1 && x.is("CREATE");
            if (NOT_READ.contains(x.text()) && !showCreate)
                return Outcome.refuse("This cannot be accepted as a read, because it contains " + x.text() + ". If that is the name of a column or table, quote it");
            if (first.startsWith("EXPLAIN") || first.startsWith("DESC"))
                if (x.is("ANALYZE") || x.is("ANALYSE")) return Outcome.refuse("EXPLAIN ANALYZE cannot be used, because it actually runs the statement. Remove ANALYZE");
        }
        return outcome(t, start, SqlKind.READ);
    }

    /** UPDATE, DELETE and statements that start with WITH. Counts all changes inside. */
    private static Outcome withChanges(List<Token> t, int start, String first) {
        Set<SqlKind> kinds = EnumSet.noneOf(SqlKind.class);
        for (int i = 0; i < t.size(); i++) {
            Token x = t.get(i);
            if (x.type() != Type.WORD || !NOT_READ.contains(x.text())) continue;
            switch (x.text()) {
                case "INSERT", "MERGE" -> kinds.add(i + 2 < t.size() && t.get(i + 1).is("OR") && t.get(i + 2).is("REPLACE") ? SqlKind.RISKY_CHANGE : SqlKind.CHANGE);
                case "UPDATE", "DELETE" -> {
                    if (i > 0 && t.get(i - 1).is("FOR")) return Outcome.refuse("FOR UPDATE, which locks rows, is not supported");
                    boolean replaces = i + 2 < t.size() && t.get(i + 1).is("OR") && t.get(i + 2).is("REPLACE");
                    kinds.add(partOfAnother(t, i) || hasWhere(t, i) && !replaces ? SqlKind.CHANGE : SqlKind.RISKY_CHANGE);
                }
                case "INTO" -> {
                    if (i == 0 || !(t.get(i - 1).is("INSERT") || t.get(i - 1).is("MERGE") || t.get(i - 1).is("IGNORE")))
                        return Outcome.refuse("SELECT … INTO is not supported");
                }
                default -> {
                    return Outcome.refuse(x.text() + " is not supported in this statement");
                }
            }
        }
        if (kinds.isEmpty()) return first.equals("WITH") ? outcome(t, start, SqlKind.READ) : Outcome.refuse("The kind of this SQL cannot be determined");
        return outcome(t, start, kinds);
    }

    /** Whether WHERE follows inside the same parentheses. */
    private static boolean hasWhere(List<Token> t, int from) {
        int depth = t.get(from).depth();
        for (int i = from + 1; i < t.size() && t.get(i).depth() >= depth; i++)
            if (t.get(i).depth() == depth && t.get(i).is("WHERE")) return true;
        return false;
    }
}
