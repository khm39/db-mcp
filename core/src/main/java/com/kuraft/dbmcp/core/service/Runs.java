package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.Cancellation;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The SQL that this process has run. */
final class Runs {
    private static final int KEEP = 50;

    private final Deque<Run> runs = new ArrayDeque<>();
    private int last;

    static final class Run {
        final String id;
        final String connection;
        final String sql;
        final Instant started = Instant.now();
        private final long startedNanos = System.nanoTime();
        private String status = "waiting";
        private Long elapsedMs;
        private Integer rows;
        private String error;
        private final Cancellation cancellation;

        private Run(String id, String connection, String sql, Cancellation cancellation) {
            this.id = id;
            this.cancellation = cancellation;
            this.connection = connection;
            this.sql = sql;
        }

        synchronized void running() { status = "running"; }

        synchronized void finished(int count) { end("finished", count, null); }

        synchronized void failed(ErrorCode code) { end(code == ErrorCode.CANCELLED ? "cancelled" : "failed", null, code.name()); }

        private void end(String newStatus, Integer count, String code) {
            status = newStatus;
            rows = count;
            error = code;
            elapsedMs = elapsed();
        }

        private synchronized boolean active() { return elapsedMs == null; }

        long elapsed() { return (System.nanoTime() - startedNanos) / 1_000_000; }

        synchronized Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sessionId", id);
            m.put("status", status);
            m.put("queryText", Text.cut(sql, 500));
            m.put("startedAt", started.toString());
            m.put("elapsedMs", elapsedMs == null ? elapsed() : elapsedMs);
            if (rows != null) m.put("rowCount", rows);
            if (error != null) m.put("error", error);
            return m;
        }
    }

    synchronized Run start(String connection, String sql, Cancellation cancellation) {
        Run r = new Run("q-" + ++last, connection, sql, cancellation);
        runs.addFirst(r);
        // Running ones are not removed.
        if (runs.size() > KEEP) runs.remove(lastEnded());
        return r;
    }

    private Run lastEnded() {
        for (var it = runs.descendingIterator(); it.hasNext(); ) {
            Run r = it.next();
            if (r.elapsedMs != null) return r;
        }
        return null;
    }

    synchronized List<Map<String, Object>> list(String connection) {
        List<Map<String, Object>> r = new ArrayList<>();
        for (Run x : runs) if (x.connection.equals(connection)) r.add(x.view());
        return r;
    }

    Map<String, Object> stop(String id) throws DbmcpException {
        Run found = null;
        synchronized (this) {
            for (Run r : runs) if (r.id.equals(id)) found = r;
        }
        if (found == null) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "There is no SQL with this ID: " + id + ". Check the IDs with list_recent_sql_queries");
        boolean active = found.active();
        if (active) found.cancellation.cancel();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", id);
        m.put("stopped", active);
        m.put("detail", active ? "Asked it to stop. The status in list_recent_sql_queries shows whether this was in time" : "It has already ended");
        return m;
    }
}
