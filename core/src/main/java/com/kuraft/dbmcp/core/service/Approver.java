package com.kuraft.dbmcp.core.service;

/** 人に確認する方法。MCPの承認フォームは mcp モジュールが作る。 */
public interface Approver {
    /** DECLINED は、人が断ったのか、アプリがフォームを出さずに断ったのかを見分けられない。 */
    enum Answer { ONCE, SESSION, DENIED, DECLINED, NO_ANSWER }

    /** フォームを出せる相手か。 */
    boolean available();

    Answer ask(String message, boolean offerSession);
}
