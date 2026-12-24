package com.kuraft.dbmcp.cli;

import java.io.Console;
import java.util.List;
import java.util.function.Function;

/** Talks with the person. Tests replace it with a fake. */
interface Terminal {
    void print(String line);

    /** Asks for one line. If nothing is typed, returns fallback (or asks again if it is null). */
    String line(String question);

    char[] password(String question);

    default String ask(String question, String fallback, Function<String, String> problem) {
        while (true) {
            String s = line(question + (fallback == null || fallback.isEmpty() ? "" : " [" + fallback + "]") + ": ").strip();
            if (s.isEmpty() && fallback != null) s = fallback;
            String p = s.isEmpty() && fallback == null ? "Type a value" : problem.apply(s);
            if (p == null) return s;
            print("  " + p);
        }
    }

    default boolean confirm(String question, boolean fallback) {
        String s = ask(question + (fallback ? " (Y/n)" : " (y/N)"), fallback ? "y" : "n",
                x -> x.matches("(?i)y|yes|n|no") ? null : "Type y or n");
        return s.matches("(?i)y|yes");
    }

    /** Chooses one by number. The result starts from 0. */
    default int choose(String question, List<String> options, int fallback) {
        print(question);
        for (int i = 0; i < options.size(); i++) print("  " + (i + 1) + ". " + options.get(i));
        return Integer.parseInt(ask("Number", fallback < 0 ? null : String.valueOf(fallback + 1),
                x -> x.matches("\\d{1,3}") && Integer.parseInt(x) >= 1 && Integer.parseInt(x) <= options.size() ? null : "Type a number from 1 to " + options.size())) - 1;
    }

    /** Null if this is not an interactive terminal. */
    static Terminal real() {
        Console c = System.console();
        if (c == null) return null;
        try {
            // From Java 22 on, a Console is returned even if this is not a terminal.
            if (Boolean.FALSE.equals(Console.class.getMethod("isTerminal").invoke(c))) return null;
        } catch (ReflectiveOperationException e) {
            // On Java 21, if a Console is returned, it is connected to a terminal.
        }
        return new Terminal() {
            @Override public void print(String line) {
                c.writer().println(line);
                c.flush();
            }

            @Override public String line(String question) { return required(c.readLine("%s", question)); }

            @Override public char[] password(String question) {
                char[] p = c.readPassword("%s", question);
                if (p == null) throw new Stop("Stopped, because the input ended");
                return p;
            }

            private String required(String s) {
                if (s == null) throw new Stop("Stopped, because the input ended");
                return s;
            }
        };
    }

    /** Ends the command and shows the reason. */
    final class Stop extends RuntimeException {
        Stop(String message) { super(message, null, false, false); }
    }
}
