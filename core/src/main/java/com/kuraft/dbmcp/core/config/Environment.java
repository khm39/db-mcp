package com.kuraft.dbmcp.core.config;

public enum Environment {
    DEVELOPMENT("開発"), STAGING("検証"), PRODUCTION("本番");

    public final String label;

    Environment(String label) { this.label = label; }

    public String key() { return name().toLowerCase(java.util.Locale.ROOT); }

    /** 引数で使う名前。 */
    @Override public String toString() { return key(); }
}
