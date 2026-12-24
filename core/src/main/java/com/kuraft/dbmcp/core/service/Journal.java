package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.Settings;
import com.kuraft.dbmcp.core.log.ActivityLog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Records every call. */
final class Journal {
    interface Action { Map<String, Object> run(Map<String, Object> record) throws DbmcpException; }

    private final ActivityLog log;

    Journal(ActivityLog log) { this.log = log; }

    void purge(Settings settings) { log.purge(settings.logKeepDays(), settings.changeKeepDays()); }

    /** Runs action and leaves one line whether it succeeds or fails. action adds what it learns to record. */
    Map<String, Object> logged(Caller caller, String connection, String sql, Action action) throws DbmcpException {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("time", OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS).toString());
        record.put("callId", UUID.randomUUID().toString());
        record.put("claudeSessionId", caller.session());
        record.put("tool", caller.tool());
        record.put("connection", connection);
        if (sql != null) record.put("sql", sql);
        long start = System.nanoTime();
        Map<String, Object> result = null;
        DbmcpException failure = null;
        try {
            result = action.run(record);
        } catch (DbmcpException x) {
            failure = x;
            if (x.sqlState != null) record.put("sqlState", x.sqlState);
        } catch (RuntimeException x) {
            // Even for an unexpected error, end without showing its content to the AI.
            System.err.println("db-mcp: " + x);
            for (StackTraceElement s : x.getStackTrace()) System.err.println("    at " + s);
            failure = new DbmcpException(ErrorCode.INTERNAL_ERROR, x.getClass().getSimpleName());
        }
        if (failure != null) record.put("error", failure.code.name());
        // If the call succeeded, this means that the request to stop came too late.
        if (caller.cancellation().requested()) record.put("cancelRequested", true);
        record.put("elapsedMs", (System.nanoTime() - start) / 1_000_000);
        try {
            log.write(record);
        } catch (IOException | RuntimeException x) {
            System.err.println("db-mcp: could not write the log: " + x);
            if (result != null) addWarning(result, "DB MCP could not write to its log. Tell the user about this");
        }
        if (failure != null) throw failure;
        return result;
    }

    private static void addWarning(Map<String, Object> m, String text) {
        List<Object> w = new ArrayList<>(List.of(text));
        if (m.get("warnings") instanceof List<?> old) w.addAll(old);
        m.put("warnings", w);
    }

    /**
     * The record written before a change. It would be too late to notice a missing record afterwards, so if it cannot be written, the change is not made.
     * Returns the file that keeps the parameters and the earlier rows. Null if the settings say not to keep them.
     */
    Path beforeChange(Entry e, Map<String, Object> record, List<List<Object>> parameterSets) throws DbmcpException {
        try {
            Path values = null;
            if (e.config().keepChanges()) {
                Map<String, Object> first = new LinkedHashMap<>();
                for (String key : List.of("time", "callId", "connection", "sql")) first.put(key, record.get(key));
                first.put("parameterSets", parameterSets);
                values = log.createChange((String) record.get("callId"), first);
            }
            Map<String, Object> before = new LinkedHashMap<>(record);
            before.put("phase", "before");
            log.write(before);
            return values;
        } catch (IOException | RuntimeException x) {
            throw new DbmcpException(ErrorCode.INTERNAL_ERROR, "The change was not run, because it could not be recorded in the log: " + x.getMessage());
        }
    }

    /** Nothing was changed, so discards the parameters and the earlier rows. */
    void discard(Path values) {
        if (values == null) return;
        try {
            Files.deleteIfExists(values);
        } catch (IOException x) {
            // Deleted after the retention period.
        }
    }
}
