package com.kuraft.dbmcp.core;

/** AIに返すエラーの種類と、次にどうするかの案内。 */
public enum ErrorCode {
    UNKNOWN_CONNECTION("list_database_connections で接続先の名前を確かめてください。"),
    CONNECTION_DISABLED("この接続先は設定に間違いがあって使えません。設定を直すよう、利用者に伝えてください。"),
    NOT_PERMITTED("この操作は設定で禁止されています。必要なら、設定の変更を利用者に頼んでください。"),
    APPROVAL_DECLINED("実行していません。同じ操作を繰り返さず、利用者に確かめてください。"),
    APPROVAL_UNAVAILABLE("利用者に確認できないため、実行していません。そのことを利用者に伝えてください。"),
    CONFIG_CHANGED("設定が、利用者の承認した内容と違います。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    NOT_A_READ("execute_sql_query は読み取りだけです。データや表定義の変更には、execute_sql_change を使ってください。"),
    NOT_A_CHANGE("変更のSQLではありません。読み取りには、execute_sql_query を使ってください。"),
    MULTIPLE_STATEMENTS("SQLは1文ずつ渡してください。"),
    UNCLASSIFIED("SQLの書き方を変えてください。"),
    SQL_ERROR("メッセージを読んで、SQLや名前を直してください。"),
    TIMEOUT("条件を絞ってください。DBの側では処理が続いている可能性があります。"),
    CANCELLED("cancel_sql_query か、利用者の中断で止めました。"),
    CONNECTION_FAILED("DBに接続できません。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    DRIVER_FAILED("1回だけやり直し、だめなら利用者に伝えてください。"),
    DRIVER_NOT_INSTALLED("JDBCドライバが登録されていません。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    SECRET_UNAVAILABLE("保管したパスワードを使えません。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    WRITE_ACCOUNT_MISSING("この接続先では、まだ書き込めません。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    PREVIEW_UNAVAILABLE("取り消せない変更なので、下見はできません。execute_sql_change を使うと、利用者の設定に従って実行します。"),
    ROW_COUNT_MISMATCH("変更は取り消しました。preview_sql_change で、変わる行が意図したものかを確かめてください。確かめるまで、同じSQLの expectedRowCount だけを変えて実行することはできません。"),
    PREVIEW_REQUIRED("先に preview_sql_change で同じSQLを下見し、変わる行が意図したものかを確かめてください。"),
    APPROVED_COUNT_CHANGED("変更は取り消しました。もう一度実行すると、新しい件数で利用者に確認します。"),
    ROW_COUNT_UNKNOWN("変更はしていません。行数を数えられないので、確認なしでは実行できません。このことを利用者に伝えてください。"),
    TOO_MANY_ROWS("変更は取り消しました。条件を絞るか、分けて実行してください。上限は、利用者が接続先の設定の max_changed_rows で変えられます。"),
    OUTCOME_UNKNOWN("変更が確定したかどうか分かりません。やり直す前に、execute_sql_query で今の値を確かめてください。"),
    RESULT_EXPIRED("取っておいた結果はもうありません。必要なら、SQLを実行し直してください。"),
    BUSY("同じ接続先で別のSQLを実行中です。少し待ってからやり直してください。"),
    INVALID_ARGUMENT("入力を直してください。"),
    INTERNAL_ERROR("DB MCPの中で問題が起きました。利用者に伝えてください。");

    public final String guidance;

    ErrorCode(String guidance) { this.guidance = guidance; }
}
