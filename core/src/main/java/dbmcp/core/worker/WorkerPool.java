package dbmcp.core.worker;

import dbmcp.core.DbmcpException;
import dbmcp.core.ErrorCode;
import dbmcp.core.config.Approvals;
import dbmcp.core.config.ConfigStore.Entry;
import dbmcp.core.config.ConnectionConfig;
import dbmcp.core.config.ConnectionConfig.Use;
import dbmcp.core.config.Home;
import dbmcp.core.secret.Secrets;
import dbmcp.wire.Frames;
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

/** 接続先と用途ごとに、ドライバ用プロセスを1つずつ持つ。 */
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
        WorkerProcess process;
        String fingerprint;
        int users;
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
        // H2のファイルは、1つのプロセスからしか開けない。読み取りと書き込みを同時にしない。
        ReentrantLock turn = e.driver().profile().equals("h2") ? turns.computeIfAbsent(e.name(), k -> new ReentrantLock(true)) : null;
        boolean locked = false;
        try {
            if (turn != null && !(locked = turn.tryLock(queueLimit.toMillis(), TimeUnit.MILLISECONDS)))
                throw new DbmcpException(ErrorCode.BUSY, "順番が回ってきませんでした（" + queueLimit.toSeconds() + "秒）");
            return work.run(process(slot, e, use));
        } catch (InterruptedException x) {
            Thread.currentThread().interrupt();
            throw new DbmcpException(ErrorCode.CANCELLED, "待っている間に止められました");
        } finally {
            if (locked) turn.unlock();
            synchronized (slots) { slot.users--; }
        }
    }

    private WorkerProcess process(Slot slot, Entry e, Use use) throws DbmcpException {
        synchronized (slot) {
            String now = Approvals.fingerprint(e);
            if (slot.process != null && slot.process.isAlive() && now.equals(slot.fingerprint)) return slot.process;
            if (slot.process != null) slot.process.close();
            slot.process = null;
            slot.process = start(e, use);
            slot.fingerprint = now;
            return slot.process;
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
                    if (s.users > 0 || s.process == null || s.process.isAlive() && !s.process.isIdle(IDLE)) return false;
                    s.process.close();
                    return true;
                });
            }
        }
    }

    @Override public void close() {
        synchronized (slots) {
            closed = true;
            slots.values().forEach(s -> { if (s.process != null) s.process.close(); });
            slots.clear();
        }
    }
}
