package com.kuraft.dbmcp.core;

/** The kinds of errors returned to the AI, with guidance on what to do next. */
public enum ErrorCode {
    UNKNOWN_CONNECTION("Check the names of the connections with list_database_connections."),
    CONNECTION_DISABLED("This connection cannot be used because its settings contain mistakes. Tell the user to fix the settings."),
    NOT_PERMITTED("The settings forbid this operation. If it is needed, ask the user to change the settings."),
    APPROVAL_DECLINED("Nothing was run. Do not repeat the same operation. Check with the user."),
    APPROVAL_UNAVAILABLE("Nothing was run, because the user could not be asked for confirmation. Tell the user about this."),
    CONFIG_CHANGED("The settings differ from what the user approved. Ask the user to type this command in a terminal: "),
    NOT_A_READ("execute_sql_query only reads. To change data or the schema, use execute_sql_change."),
    NOT_A_CHANGE("This SQL is not a change. To read, use execute_sql_query."),
    MULTIPLE_STATEMENTS("Pass one SQL statement at a time."),
    UNCLASSIFIED("Write the SQL in a different way."),
    SQL_ERROR("Read the message and correct the SQL or the names."),
    TIMEOUT("Narrow down the conditions. The database may still be working on it."),
    CANCELLED("It was stopped by cancel_sql_query or by the user."),
    CONNECTION_FAILED("The database cannot be reached. Ask the user to type this command in a terminal: "),
    DRIVER_FAILED("Retry only once. If it fails again, tell the user."),
    DRIVER_NOT_INSTALLED("The JDBC driver is not registered. Ask the user to type this command in a terminal: "),
    SECRET_UNAVAILABLE("The stored password cannot be used. Ask the user to type this command in a terminal: "),
    WRITE_ACCOUNT_MISSING("Writing is not set up for this connection yet. Ask the user to type this command in a terminal: "),
    PREVIEW_UNAVAILABLE("This change cannot be rolled back, so it cannot be previewed. execute_sql_change runs it according to the user's settings."),
    ROW_COUNT_MISMATCH("The change was rolled back. Use preview_sql_change to check that the rows it affects are the intended ones. Until you do, you cannot run the same SQL again with only expectedRowCount changed."),
    PREVIEW_REQUIRED("First preview the same SQL with preview_sql_change, and check that the rows it affects are the intended ones."),
    APPROVED_COUNT_CHANGED("The change was rolled back. If you run it again, the user is asked to confirm the new count."),
    ROW_COUNT_UNKNOWN("Nothing was changed. The rows cannot be counted, so this cannot run without confirmation. Tell the user about this."),
    TOO_MANY_ROWS("The change was rolled back. Narrow down the conditions, or run it in parts. The user can change the limit with max_changed_rows in the connection's settings."),
    OUTCOME_UNKNOWN("It is not known whether the change was committed. Before trying again, check the current values with execute_sql_query."),
    RESULT_EXPIRED("The stored result is no longer available. Run the SQL again if you need it."),
    BUSY("Another SQL statement is running on the same connection. Wait a little and try again."),
    INVALID_ARGUMENT("Correct the input."),
    INTERNAL_ERROR("A problem occurred inside DB MCP. Tell the user about this.");

    public final String guidance;

    ErrorCode(String guidance) { this.guidance = guidance; }
}
