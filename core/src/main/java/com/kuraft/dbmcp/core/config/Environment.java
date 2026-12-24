package com.kuraft.dbmcp.core.config;

public enum Environment {
    DEVELOPMENT("development"), STAGING("staging"), PRODUCTION("production");

    public final String label;

    Environment(String label) { this.label = label; }

    public String key() { return name().toLowerCase(java.util.Locale.ROOT); }

    /** The name used in arguments. */
    @Override public String toString() { return key(); }
}
