package com.kuraft.dbmcp.core;

/** A failure of a known kind. command is the command that the user should type. */
public final class DbmcpException extends Exception {
    public final ErrorCode code;
    public final String command;
    public final String sqlState;
    public final Integer vendorCode;

    public DbmcpException(ErrorCode code, String message) {
        this(code, message, null, null, null);
    }

    public DbmcpException(ErrorCode code, String message, String command) {
        this(code, message, command, null, null);
    }

    public DbmcpException(ErrorCode code, String message, String command, String sqlState, Integer vendorCode) {
        super(message);
        this.code = code;
        this.command = command;
        this.sqlState = sqlState;
        this.vendorCode = vendorCode;
    }

    public DbmcpException withCommand(String newCommand) {
        return new DbmcpException(code, getMessage(), newCommand, sqlState, vendorCode);
    }
}
