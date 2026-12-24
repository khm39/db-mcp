package com.kuraft.dbmcp.core;

import java.util.ArrayList;
import java.util.List;

/** The signal to stop a call partway. Used both by the AI's cancel_sql_query and when the user interrupts (Esc). */
public final class Cancellation {
    private final List<Runnable> actions = new ArrayList<>();
    private boolean requested;

    /** Asks the call to stop. Returns only after the requested actions are done, so call it from another thread where waiting is not possible. */
    public void cancel() {
        List<Runnable> now;
        synchronized (this) {
            requested = true;
            now = List.copyOf(actions);
            actions.clear();
        }
        now.forEach(Runnable::run);
    }

    /** What to do when asked to stop. If that has already happened, runs right away in another thread. */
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
        if (requested()) throw new DbmcpException(ErrorCode.CANCELLED, "Stopped before running");
    }
}
