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

/** 接続先の設定を読み、人が承認した内容かを確かめ、ドライバ用プロセスに依頼する。 */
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

    /** 承認はまだ確かめていない。DBにつなぐ前に checkApproved を呼ぶ。 */
    Entry entry(String connectionId) throws DbmcpException { return store.connection(connectionId); }

    void checkApproved(Entry e) throws DbmcpException { approvals.check(key(), e); }

    Entry approved(String connectionId) throws DbmcpException {
        Entry e = entry(connectionId);
        checkApproved(e);
        return e;
    }

    /** doctor --write-test の結果。なければ null。 */
    Approvals.WriteTest writeTest(Entry e) throws DbmcpException { return approvals.writeTest(key(), e); }

    Map<String, Object> read(Caller caller, Entry e, Map<String, Object> request) throws DbmcpException { return call(caller, e, Use.READ, request, () -> {}); }

    /** started は、ドライバ用プロセスに依頼を送ったときに呼ぶ。 */
    Map<String, Object> call(Caller caller, Entry e, Use use, Map<String, Object> request, Runnable started) throws DbmcpException {
        return use(e, use, w -> w.call(request, timeout(e), caller.cancellation(), started));
    }

    static Duration timeout(Entry e) { return Duration.ofSeconds(e.config().limits().timeoutSeconds()); }

    /** 失敗したら、利用者に打ってもらうコマンドを足す。 */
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
