package com.kuraft.dbmcp.core.config;

/** 厳しい順に並べる。 */
public enum Permission {
    DENY, ASK, ALLOW;

    public String key() { return name().toLowerCase(java.util.Locale.ROOT); }

    public Permission stricter(Permission other) { return compareTo(other) <= 0 ? this : other; }
}
