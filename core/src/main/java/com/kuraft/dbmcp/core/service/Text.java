package com.kuraft.dbmcp.core.service;

/** 人やAIに見せる文字列の整え方。 */
final class Text {
    private Text() {}

    static String cut(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max) + "…";
    }

    /** フォームに出す1行。改行や、表示の向きを変える文字などで見た目をごまかせないようにする。 */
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
