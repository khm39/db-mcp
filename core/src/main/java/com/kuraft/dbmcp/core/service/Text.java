package com.kuraft.dbmcp.core.service;

/** Formats text to show to people and the AI. */
final class Text {
    private Text() {}

    static String cut(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max) + "…";
    }

    static String rows(long n) { return n + (n == 1 ? " row" : " rows"); }

    /** One line for the form. Keeps line breaks, characters that change the text direction and the like from faking what the form shows. */
    static String oneLine(String s, int columns) {
        StringBuilder b = new StringBuilder();
        int width = 0;
        boolean space = false;
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            int type = Character.getType(c);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                space = !b.isEmpty();
                continue;
            }
            boolean hidden = type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE || type == Character.PRIVATE_USE;
            String next = hidden ? "\uFFFD" : Character.toString(c);
            int w = (space ? 1 : 0) + (c < 0x1100 || hidden ? 1 : 2);
            if (width + w > columns) return b + " …";
            if (space) b.append(' ');
            space = false;
            b.append(next);
            width += w;
        }
        return b.toString();
    }
}
