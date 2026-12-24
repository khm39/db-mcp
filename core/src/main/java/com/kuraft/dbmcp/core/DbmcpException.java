package com.kuraft.dbmcp.core;

/** 決まった種類の失敗。command は、利用者に打ってもらうコマンド。 */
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
