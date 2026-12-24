package com.kuraft.dbmcp.core.service;

/** 人に確認する方法。MCPの承認フォームは mcp モジュールが作る。 */
public interface Approver {
    enum Answer { ONCE, SESSION, DENIED, NO_ANSWER }

    /** フォームを出せる相手か。 */
    boolean available();

    Answer ask(String message, boolean offerSession);
}
