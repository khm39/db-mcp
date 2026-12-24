package com.kuraft.dbmcp.core.sql;

/** How to read the notations that differ between dialects. Each combination is one reading. */
record Reading(
        Backslash backslash,
        boolean dashNeedsSpace, // -- starts a comment only if white space follows (MySQL)
        boolean hashComment, // # starts a comment up to the end of the line (MySQL)
        boolean nestedComment, // /* */ can be nested (PostgreSQL and others)
        boolean dollarQuote, // $$ … $$ (PostgreSQL)
        boolean qQuote, // q'[ … ]' (Oracle)
        boolean eString, // \ has an effect only inside E'…' (PostgreSQL)
        boolean bracketName, // [name] (SQL Server)
        boolean backtickName, // `name` (MySQL)
        boolean crEndsComment, // CR alone also ends a line comment
        boolean slashComment) { // // starts a comment up to the end of the line (H2)

    /** The effect of \ inside quotes. */
    enum Backslash { NONE, SINGLE_QUOTES, ALL_QUOTES }
}
