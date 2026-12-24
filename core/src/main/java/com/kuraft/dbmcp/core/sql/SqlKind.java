package com.kuraft.dbmcp.core.sql;

/** 権限を決める単位になる、操作の4つの種類。 */
public enum SqlKind {
    READ("read", "読み取り"),
    CHANGE("change", "データの変更"),
    RISKY_CHANGE("risky_change", "危険な変更"),
    SCHEMA("schema", "表定義の変更");

    public final String key;
    public final String label;

    SqlKind(String key, String label) {
        this.key = key;
        this.label = label;
    }
}
