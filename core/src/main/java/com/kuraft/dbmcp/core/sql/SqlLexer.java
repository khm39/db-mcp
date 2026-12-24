package com.kuraft.dbmcp.core.sql;

import com.kuraft.dbmcp.core.sql.Reading.Backslash;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** SQLを、単語、記号、引用符付きの部分に分ける。コメントは捨てる。 */
final class SqlLexer {
    enum Type { WORD, SYMBOL, QUOTED }

    /** depth は、かっこの深さ。開きかっこは外側の深さを持つ。start と end は、もとのSQLでの位置。 */
    record Token(Type type, String text, int depth, int start, int end) {
        boolean is(String word) { return type == Type.WORD && text.equals(word); }
        boolean symbol(char c) { return type == Type.SYMBOL && text.charAt(0) == c; }
    }

    /** この読み方では、SQLとして読めない。 */
    static final class UnreadableException extends Exception {
        UnreadableException(String message) { super(message, null, false, false); }
    }

    private final String s;
    private final Reading r;
    private final List<Token> tokens = new ArrayList<>();
    private int i;
    private int depth;

    private SqlLexer(String s, Reading r) {
        this.s = s;
        this.r = r;
    }

    /** 文の終わりの ; は含めない。 */
    static List<Token> read(String sql, Reading reading) throws UnreadableException {
        SqlLexer lexer = new SqlLexer(sql, reading);
        while (lexer.i < sql.length()) lexer.next();
        List<Token> t = lexer.tokens;
        return !t.isEmpty() && t.getLast().symbol(';') ? t.subList(0, t.size() - 1) : t;
    }

    private void next() throws UnreadableException {
        char c = s.charAt(i);
        if (c == 0) throw new UnreadableException("使えない文字があります");
        if (Character.isWhitespace(c)) {
            i++;
        } else if (c == '-' && at(1) == '-' && dashStartsComment()) {
            lineComment();
        } else if (c == '#' && r.hashComment()) {
            lineComment();
        } else if (c == '/' && at(1) == '/' && r.slashComment()) {
            lineComment();
        } else if (c == '/' && at(1) == '*') {
            blockComment();
        } else if (c == '\'') {
            quoted('\'', r.backslash() != Backslash.NONE);
        } else if (c == '"') {
            quoted('"', r.backslash() == Backslash.ALL_QUOTES);
        } else if (c == '`' && r.backtickName()) {
            quoted('`', false);
        } else if (c == '[' && r.bracketName()) {
            quoted(']', false);
        } else if (c == '$' && r.dollarQuote() && dollarQuoted()) {
            return;
        } else if (isWord(c)) {
            word();
        } else {
            if (c == ')') depth--;
            i++;
            add(Type.SYMBOL, String.valueOf(c), i - 1);
            if (c == '(') depth++;
        }
    }

    /** start から今の位置までを、1つの部分として足す。 */
    private void add(Type type, String text, int start) { tokens.add(new Token(type, text, depth, start, i)); }

    private char at(int offset) { return i + offset < s.length() ? s.charAt(i + offset) : '\n'; }

    private boolean dashStartsComment() {
        char after = at(2);
        return !r.dashNeedsSpace() || Character.isWhitespace(after) || Character.isISOControl(after);
    }

    private void lineComment() {
        while (i < s.length() && s.charAt(i) != '\n' && !(r.crEndsComment() && s.charAt(i) == '\r')) i++;
    }

    private void blockComment() throws UnreadableException {
        // MySQLとMariaDBは、コメントに見えるこの形の中身を実行する。
        if (at(2) == '!' || at(2) == 'M' && at(3) == '!') throw new UnreadableException("/*! … */ は中身が実行されることがあるので使えません");
        int level = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '/' && at(1) == '*' && (level == 0 || r.nestedComment())) {
                level++;
                i += 2;
            } else if (s.charAt(i) == '*' && at(1) == '/') {
                level--;
                i += 2;
                if (level == 0) return;
            } else {
                i++;
            }
        }
        throw new UnreadableException("コメントが閉じていません");
    }

    /** 閉じる引用符まで進む。2つ続く引用符は、中の1文字と読む。 */
    private void quoted(char close, boolean backslash) throws UnreadableException {
        int start = i;
        for (i++; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && backslash) {
                i++;
            } else if (c == close) {
                if (at(1) != close || i + 1 >= s.length()) {
                    i++;
                    add(Type.QUOTED, "", start);
                    return;
                }
                i++;
            }
        }
        throw new UnreadableException("引用符が閉じていません");
    }

    private boolean dollarQuoted() throws UnreadableException {
        int end = i + 1;
        while (end < s.length() && isWord(s.charAt(end)) && s.charAt(end) != '$') end++;
        if (end >= s.length() || s.charAt(end) != '$' || Character.isDigit(at(1))) return false;
        String tag = s.substring(i, end + 1);
        int close = s.indexOf(tag, end + 1);
        if (close < 0) throw new UnreadableException("$$ が閉じていません");
        int start = i;
        i = close + tag.length();
        add(Type.QUOTED, "", start);
        return true;
    }

    private static boolean isWord(char c) {
        return c == '_' || c == '$' || c >= 0x80 || Character.isLetterOrDigit(c);
    }

    private void word() throws UnreadableException {
        int start = i;
        while (i < s.length() && isWord(s.charAt(i)) && !Character.isWhitespace(s.charAt(i))) i++;
        String text = s.substring(start, i).toUpperCase(Locale.ROOT);
        if (at(0) == '\'' && i < s.length()) {
            if (r.eString() && text.equals("E")) {
                quoted('\'', true);
                return;
            }
            if (r.qQuote() && (text.equals("Q") || text.equals("NQ"))) {
                qQuoted();
                return;
            }
        }
        // 「1INTO」のように、数字に続けて書いた単語を別の単語と読むDBがある。
        if (Character.isDigit(text.charAt(0)) || text.charAt(0) == '$')
            for (String w : SqlClassifier.NOT_READ)
                if (text.length() > w.length() && text.endsWith(w)) text = w;
        add(Type.WORD, text, start);
    }

    private void qQuoted() throws UnreadableException {
        char open = at(1);
        char close = switch (open) {
            case '[' -> ']';
            case '(' -> ')';
            case '{' -> '}';
            case '<' -> '>';
            default -> open;
        };
        int end = s.indexOf(close + "'", i + 2);
        if (end < 0) throw new UnreadableException("q' … ' が閉じていません");
        int start = i;
        i = end + 2;
        add(Type.QUOTED, "", start);
    }
}
