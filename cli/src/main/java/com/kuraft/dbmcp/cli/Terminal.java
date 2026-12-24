package com.kuraft.dbmcp.cli;

import java.io.Console;
import java.util.List;
import java.util.function.Function;

/** 人との対話。試験では偽物に差し替える。 */
interface Terminal {
    void print(String line);

    /** 1行を尋ねる。何も打たなければ fallback（null なら打ち直し）。 */
    String line(String question);

    char[] password(String question);

    default String ask(String question, String fallback, Function<String, String> problem) {
        while (true) {
            String s = line(question + (fallback == null || fallback.isEmpty() ? "" : " [" + fallback + "]") + ": ").strip();
            if (s.isEmpty() && fallback != null) s = fallback;
            String p = s.isEmpty() && fallback == null ? "入力してください" : problem.apply(s);
            if (p == null) return s;
            print("  " + p);
        }
    }

    default boolean confirm(String question, boolean fallback) {
        String s = ask(question + (fallback ? "（Y/n）" : "（y/N）"), fallback ? "y" : "n",
                x -> x.matches("(?i)y|yes|n|no|はい|いいえ") ? null : "y か n を入力してください");
        return s.matches("(?i)y|yes|はい");
    }

    /** 番号で1つ選ぶ。戻り値は0から。 */
    default int choose(String question, List<String> options, int fallback) {
        print(question);
        for (int i = 0; i < options.size(); i++) print("  " + (i + 1) + ". " + options.get(i));
        return Integer.parseInt(ask("番号", fallback < 0 ? null : String.valueOf(fallback + 1),
                x -> x.matches("\\d{1,3}") && Integer.parseInt(x) >= 1 && Integer.parseInt(x) <= options.size() ? null : "1 から " + options.size() + " の番号を入力してください")) - 1;
    }

    /** 対話できる端末でなければ null。 */
    static Terminal real() {
        Console c = System.console();
        if (c == null) return null;
        try {
            // Java 22以降は、端末でなくても Console が返る。
            if (Boolean.FALSE.equals(Console.class.getMethod("isTerminal").invoke(c))) return null;
        } catch (ReflectiveOperationException e) {
            // Java 21では、Console が返れば端末につながっている。
        }
        return new Terminal() {
            @Override public void print(String line) {
                c.writer().println(line);
                c.flush();
            }

            @Override public String line(String question) { return required(c.readLine("%s", question)); }

            @Override public char[] password(String question) {
                char[] p = c.readPassword("%s", question);
                if (p == null) throw new Stop("入力が終わったので、やめました");
                return p;
            }

            private String required(String s) {
                if (s == null) throw new Stop("入力が終わったので、やめました");
                return s;
            }
        };
    }

    /** 理由を示してコマンドを終える。 */
    final class Stop extends RuntimeException {
        Stop(String message) { super(message, null, false, false); }
    }
}
