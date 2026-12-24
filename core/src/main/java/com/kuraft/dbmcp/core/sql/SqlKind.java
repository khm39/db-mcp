package com.kuraft.dbmcp.core.sql;

/** The four kinds of operations that permissions are set for. */
public enum SqlKind {
    READ("read", "read"),
    CHANGE("change", "data change"),
    RISKY_CHANGE("risky_change", "risky change"),
    SCHEMA("schema", "schema change");

    public final String key;
    public final String label;

    SqlKind(String key, String label) {
        this.key = key;
        this.label = label;
    }
}
