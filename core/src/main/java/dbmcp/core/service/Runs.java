package dbmcp.core.service;

import dbmcp.core.DbmcpException;
import dbmcp.core.ErrorCode;
import dbmcp.core.worker.WorkerProcess;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** このプロセスで実行したSQLの一覧。 */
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
        private WorkerProcess.Running running;
        private boolean stopRequested;

        private Run(String id, String connection, String sql) {
            this.id = id;
            this.connection = connection;
            this.sql = sql;
        }

        void running(WorkerProcess.Running r) {
            boolean stop;
            synchronized (this) {
                running = r;
                status = "running";
                stop = stopRequested;
            }
            if (stop) Thread.ofVirtual().start(r::stop);
        }

        /** 実行の前に、止めるよう頼まれていないかを確かめる。 */
        synchronized void checkStopped() throws DbmcpException {
            if (stopRequested) throw new DbmcpException(ErrorCode.CANCELLED, "実行する前に止めました");
        }

        synchronized void finished(int count) { end("finished", count, null); }

        synchronized void failed(ErrorCode code) { end(code == ErrorCode.CANCELLED ? "cancelled" : "failed", null, code.name()); }

        private void end(String newStatus, Integer count, String code) {
            status = newStatus;
            rows = count;
            error = code;
            running = null;
            elapsedMs = elapsed();
        }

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

    synchronized Run start(String connection, String sql) {
        Run r = new Run("q-" + ++last, connection, sql);
        runs.addFirst(r);
        // 実行中のものは消さない。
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
        if (found == null) throw new DbmcpException(ErrorCode.INVALID_ARGUMENT, "この番号のSQLはありません: " + id + "。番号は list_recent_sql_queries で確かめてください");
        WorkerProcess.Running running;
        boolean wasActive;
        synchronized (found) {
            wasActive = found.elapsedMs == null;
            if (wasActive) found.stopRequested = true;
            running = found.running;
        }
        if (running != null) running.stop();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", id);
        m.put("stopped", wasActive);
        m.put("detail", wasActive ? "止めました" : "すでに終わっています");
        return m;
    }
}
