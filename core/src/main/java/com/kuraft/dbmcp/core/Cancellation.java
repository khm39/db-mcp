package com.kuraft.dbmcp.core;

import java.util.ArrayList;
import java.util.List;

/** 1回の呼び出しを、途中でやめるための合図。AIの cancel_sql_query と、利用者の中断（Esc）の両方で使う。 */
public final class Cancellation {
    private final List<Runnable> actions = new ArrayList<>();
    private boolean requested;

    /** やめるよう頼む。頼んだことが済むまで戻らないので、待てない所では別のスレッドから呼ぶ。 */
    public void cancel() {
        List<Runnable> now;
        synchronized (this) {
            requested = true;
            now = List.copyOf(actions);
            actions.clear();
        }
        now.forEach(Runnable::run);
    }

    /** やめるよう頼まれたときに行うこと。もう頼まれていれば、すぐに別のスレッドで行う。 */
    public void onCancel(Runnable action) {
        synchronized (this) {
            if (!requested) {
                actions.add(action);
                return;
            }
        }
        Thread.ofVirtual().start(action);
    }

    public synchronized boolean requested() { return requested; }

    public void check() throws DbmcpException {
        if (requested()) throw new DbmcpException(ErrorCode.CANCELLED, "実行する前に止めました");
    }
}
