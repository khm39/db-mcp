package com.kuraft.dbmcp.worker;

import java.util.LinkedHashMap;
import java.util.Map;

/** A failure returned to DB MCP. The codes are those in the error table of the design document. */
final class Failure extends Exception {
    final String code;
    final String sqlState;
    final Integer vendorCode;

    Failure(String code, String message) {
        this(code, message, null, null);
    }

    Failure(String code, String message, String sqlState, Integer vendorCode) {
        super(message, null, false, false);
        this.code = code;
        this.sqlState = sqlState;
        this.vendorCode = vendorCode;
    }

    Map<String, Object> toMessage() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", getMessage());
        if (sqlState != null) m.put("sqlState", sqlState);
        if (vendorCode != null) m.put("vendorCode", vendorCode);
        return m;
    }
}
