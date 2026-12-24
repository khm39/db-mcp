package com.kuraft.dbmcp.core.config;

/** The limits for the size of results and for time. */
public record Limits(int maxRows, int maxChangedRows, int maxResultChars, int maxValueChars, int timeoutSeconds) {
    public static final Limits DEFAULT = new Limits(100, 1000, 20_000, 500, 30);
    public static final int MAX_ROWS = 1000;

    static Limits read(Toml t, Limits base) {
        t.allow("max_rows", "max_changed_rows", "max_result_chars", "max_value_chars", "timeout_seconds");
        return new Limits(t.integer("max_rows", base.maxRows, 1, MAX_ROWS), t.integer("max_changed_rows", base.maxChangedRows, 1, 1_000_000),
                t.integer("max_result_chars", base.maxResultChars, 1000, 100_000), t.integer("max_value_chars", base.maxValueChars, 20, 10_000),
                t.integer("timeout_seconds", base.timeoutSeconds, 1, 300));
    }
}
