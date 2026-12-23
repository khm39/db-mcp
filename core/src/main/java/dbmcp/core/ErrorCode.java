package dbmcp.core;

/** AIに返すエラーの種類と、次にどうするかの案内。 */
public enum ErrorCode {
    UNKNOWN_CONNECTION("list_database_connections で接続先の名前を確かめてください。"),
    CONNECTION_DISABLED("この接続先は設定に間違いがあって使えません。設定を直すよう、利用者に伝えてください。"),
    NOT_PERMITTED("この操作は設定で禁止されています。必要なら、設定の変更を利用者に頼んでください。"),
    APPROVAL_DECLINED("実行していません。同じ操作を繰り返さず、利用者に確かめてください。"),
    APPROVAL_UNAVAILABLE("利用者に確認できないため、実行していません。そのことを利用者に伝えてください。"),
    CONFIG_CHANGED("設定が、利用者の承認した内容と違います。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    NOT_A_READ("execute_sql_query は読み取りだけです。この版では、データや表定義を変更できません。"),
    MULTIPLE_STATEMENTS("SQLは1文ずつ渡してください。"),
    UNCLASSIFIED("SQLの書き方を変えてください。"),
    SQL_ERROR("メッセージを読んで、SQLや名前を直してください。"),
    TIMEOUT("条件を絞ってください。DBの側では処理が続いている可能性があります。"),
    CANCELLED("cancel_sql_query で止められました。"),
    CONNECTION_FAILED("DBに接続できません。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    DRIVER_FAILED("1回だけやり直し、だめなら利用者に伝えてください。"),
    DRIVER_NOT_INSTALLED("JDBCドライバが登録されていません。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    SECRET_UNAVAILABLE("保管したパスワードを使えません。利用者に、端末で次のコマンドを打つよう頼んでください: "),
    RESULT_EXPIRED("取っておいた結果はもうありません。必要なら、SQLを実行し直してください。"),
    BUSY("同じ接続先で別のSQLを実行中です。少し待ってからやり直してください。"),
    INVALID_ARGUMENT("入力を直してください。"),
    INTERNAL_ERROR("dbmcpの中で問題が起きました。利用者に伝えてください。");

    public final String guidance;

    ErrorCode(String guidance) { this.guidance = guidance; }
}
