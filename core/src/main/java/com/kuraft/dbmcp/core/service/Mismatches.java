package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.wire.Frames;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers the changes that were rolled back because the expected row count did not match.
 * Checking the count would mean nothing if the AI could just copy the count from the error, so such a retry is refused until a preview has checked the affected rows.
 */
final class Mismatches {
    private static final int KEEP = 100;

    private final Map<String, Long> expected = new LinkedHashMap<>();

    /** If only the white space differs, it counts as the same change. */
    private static String key(String connection, Changes.Request q) {
        return connection + "\n" + q.sql().strip().replaceAll("\\s+", " ") + "\n" + Frames.JSON.writeValueAsString(q.parameterSets());
    }

    synchronized void stopped(String connection, Changes.Request q) {
        expected.put(key(connection, q), q.expectedRows());
        if (expected.size() > KEEP) expected.remove(expected.keySet().iterator().next());
    }

    synchronized void previewed(String connection, Changes.Request q) { expected.remove(key(connection, q)); }

    /** With the same expected count, the data itself may have been corrected, so let it through. */
    synchronized void check(String connection, Changes.Request q) throws DbmcpException {
        Long before = expected.get(key(connection, q));
        if (before != null && !before.equals(q.expectedRows()))
            throw new DbmcpException(ErrorCode.PREVIEW_REQUIRED, "The same change was just rolled back because the expected row count did not match. It cannot be retried with only the count changed");
    }
}
