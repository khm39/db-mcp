package com.kuraft.dbmcp.core.worker;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.secret.Secrets;
import com.kuraft.dbmcp.wire.Frames;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Keeps one driver process for each connection and purpose. */
public final class WorkerPool implements AutoCloseable {
    private static final Duration IDLE = Duration.ofMinutes(5);

    private final Home home;
    private final Path workerJar;
    private final Secrets secrets;
    private final Duration queueLimit;
    private final Map<String, Slot> slots = new HashMap<>();
    private final Map<String, ReentrantLock> turns = new ConcurrentHashMap<>();
    private boolean closed;

    private static final class Slot {
        Worker worker;
        int users;
    }

    /** A running process. Even once it is no longer to be used, it is not closed until the running requests are done. */
    private static final class Worker {
        final WorkerProcess process;
        final String fingerprint;
        private int users;
        private boolean retired;

        Worker(WorkerProcess process, String fingerprint) {
            this.process = process;
            this.fingerprint = fingerprint;
        }

        /** Starts using it. False if it can no longer be used. */
        synchronized boolean enter() {
            if (retired || !process.isAlive()) return false;
            users++;
            return true;
        }

        synchronized void leave() {
            users--;
            if (retired && users == 0) process.close();
        }

        synchronized void retire() {
            retired = true;
            if (users == 0) process.close();
        }
    }

    public interface Work<T> { T run(WorkerProcess process) throws DbmcpException; }

    public WorkerPool(Home home, Path workerJar, Secrets secrets, Duration queueLimit) {
        this.home = home;
        this.workerJar = workerJar;
        this.secrets = secrets;
        this.queueLimit = queueLimit;
        Thread.ofVirtual().start(this::closeIdle);
    }

    public <T> T use(Entry e, Use use, Work<T> work) throws DbmcpException {
        Slot slot;
        synchronized (slots) {
            slot = slots.computeIfAbsent(e.name() + "/" + use.key(), k -> new Slot());
            slot.users++;
        }
        // Only one process at a time can open an H2 file, so never read and write at the same time.
        ReentrantLock turn = e.driver().profile().equals("h2") ? turns.computeIfAbsent(e.name(), k -> new ReentrantLock(true)) : null;
        boolean locked = false;
        try {
            if (turn != null && !(locked = turn.tryLock(queueLimit.toMillis(), TimeUnit.MILLISECONDS)))
                throw new DbmcpException(ErrorCode.BUSY, "Its turn did not come (" + queueLimit.toSeconds() + " seconds)");
            return run(worker(slot, e, use), work);
        } catch (InterruptedException x) {
            Thread.currentThread().interrupt();
            throw new DbmcpException(ErrorCode.CANCELLED, "Stopped while waiting");
        } finally {
            if (locked) turn.unlock();
            synchronized (slots) { slot.users--; }
        }
    }

    private static <T> T run(Worker worker, Work<T> work) throws DbmcpException {
        try {
            return work.run(worker.process);
        } catch (DbmcpException x) {
            // The password may have changed. A process gets it only once at the start, so next time begin with getting the password again.
            if (x.code == ErrorCode.CONNECTION_FAILED) worker.retire();
            throw x;
        } finally {
            worker.leave();
        }
    }

    /** Returns a process that is already marked as in use. Call leave when done. */
    private Worker worker(Slot slot, Entry e, Use use) throws DbmcpException {
        synchronized (slot) {
            String now = Approvals.fingerprint(e);
            if (slot.worker != null) {
                if (now.equals(slot.worker.fingerprint) && slot.worker.enter()) return slot.worker;
                slot.worker.retire();
                slot.worker = null;
            }
            Worker started = new Worker(start(e, use), now);
            if (!started.enter()) throw new DbmcpException(ErrorCode.DRIVER_FAILED, "The driver process ended right after it started");
            slot.worker = started;
            return started;
        }
    }

    private WorkerProcess start(Entry e, Use use) throws DbmcpException {
        ConnectionConfig c = e.config();
        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("type", "hello");
        hello.put("protocol", Frames.PROTOCOL);
        hello.put("driverClass", e.driver().driverClass());
        hello.put("profile", e.driver().profile());
        List<Map<String, Object>> jars = new ArrayList<>();
        e.driver().jars().forEach(j -> jars.add(Map.of("path", e.driver().path(home, j).toString(), "sha256", j.sha256())));
        hello.put("jars", jars);
        Map<String, Object> configure = new LinkedHashMap<>();
        configure.put("type", "configure");
        configure.put("use", use.key());
        configure.put("url", c.url());
        configure.put("user", c.account(use).user());
        configure.put("password", secrets.password(c, use));
        configure.put("properties", c.properties());
        return new WorkerProcess(workerJar, hello, configure, queueLimit, home.work());
    }

    private void closeIdle() {
        while (true) {
            try {
                Thread.sleep(Duration.ofSeconds(20));
            } catch (InterruptedException e) {
                return;
            }
            synchronized (slots) {
                if (closed) return;
                slots.values().removeIf(s -> {
                    if (s.users > 0 || s.worker == null || s.worker.process.isAlive() && !s.worker.process.isIdle(IDLE)) return false;
                    s.worker.retire();
                    return true;
                });
            }
        }
    }

    @Override public void close() {
        synchronized (slots) {
            closed = true;
            slots.values().forEach(s -> { if (s.worker != null) s.worker.process.close(); });
            slots.clear();
        }
    }
}
