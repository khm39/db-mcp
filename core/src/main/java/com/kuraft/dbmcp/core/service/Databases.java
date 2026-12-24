package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.secret.Key;
import com.kuraft.dbmcp.core.secret.Secrets;
import com.kuraft.dbmcp.core.worker.WorkerPool;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/** Reads the connection settings, checks that a person approved them, and sends requests to the driver process. */
final class Databases implements AutoCloseable {
    private static final Duration QUEUE_LIMIT = Duration.ofSeconds(30);

    final ConfigStore store;
    private final Approvals approvals;
    private final WorkerPool pool;

    Databases(ConfigStore store, Path workerJar) {
        this.store = store;
        this.approvals = new Approvals(store.home());
        this.pool = new WorkerPool(store.home(), workerJar, new Secrets(store), QUEUE_LIMIT);
    }

    private Key key() throws DbmcpException { return Key.load(store.settings().keyFile()); }

    /** The approval has not been checked yet. Call checkApproved before connecting to the database. */
    Entry entry(String connectionId) throws DbmcpException { return store.connection(connectionId); }

    void checkApproved(Entry e) throws DbmcpException { approvals.check(key(), e); }

    Entry approved(String connectionId) throws DbmcpException {
        Entry e = entry(connectionId);
        checkApproved(e);
        return e;
    }

    /** The result of doctor --write-test, or null. */
    Approvals.WriteTest writeTest(Entry e) throws DbmcpException { return approvals.writeTest(key(), e); }

    Map<String, Object> read(Caller caller, Entry e, Map<String, Object> request) throws DbmcpException { return call(caller, e, Use.READ, request, () -> {}); }

    /** started is called when the request has been sent to the driver process. */
    Map<String, Object> call(Caller caller, Entry e, Use use, Map<String, Object> request, Runnable started) throws DbmcpException {
        return use(e, use, w -> w.call(request, timeout(e), caller.cancellation(), started));
    }

    static Duration timeout(Entry e) { return Duration.ofSeconds(e.config().limits().timeoutSeconds()); }

    /** If it fails, adds the command that the user should type. */
    <T> T use(Entry e, Use use, WorkerPool.Work<T> work) throws DbmcpException {
        try {
            return pool.use(e, use, work);
        } catch (DbmcpException x) {
            if (x.command != null) throw x;
            if (x.code == ErrorCode.CONNECTION_FAILED) throw x.withCommand("db-mcp doctor " + e.name());
            if (x.code == ErrorCode.DRIVER_NOT_INSTALLED) throw x.withCommand("db-mcp driver install " + e.config().driver());
            throw x;
        }
    }

    @Override public void close() { pool.close(); }
}
