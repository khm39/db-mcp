package com.kuraft.dbmcp.core.sql;

/** 方言で変わる書き方を、どう読むか。1つの組み合わせが1つの読み方になる。 */
record Reading(
        Backslash backslash,
        boolean dashNeedsSpace, // -- の直後に空白がなければコメントにしない（MySQL）
        boolean hashComment, // # から行末までコメント（MySQL）
        boolean nestedComment, // /* */ を入れ子にできる（PostgreSQLなど）
        boolean dollarQuote, // $$ … $$（PostgreSQL）
        boolean qQuote, // q'[ … ]'（Oracle）
        boolean eString, // E'…' の中だけ \ が効く（PostgreSQL）
        boolean bracketName, // [名前]（SQL Server）
        boolean backtickName, // `名前`（MySQL）
        boolean crEndsComment, // CRだけでも行コメントが終わる
        boolean slashComment) { // // から行末までコメント（H2）

    /** 引用符の中の \ の効き方。 */
    enum Backslash { NONE, SINGLE_QUOTES, ALL_QUOTES }
}
