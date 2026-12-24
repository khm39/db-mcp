package com.kuraft.dbmcp.core.service;

/** How to ask a person for confirmation. The mcp module provides the MCP form. */
public interface Approver {
    /** DECLINED does not tell whether the person refused or the app refused without showing the form. */
    enum Answer { ONCE, SESSION, DENIED, DECLINED, NO_ANSWER }

    /** Whether the app can show a form. */
    boolean available();

    Answer ask(String message, boolean offerSession);
}
