package com.kuraft.dbmcp.core.worker;

import com.kuraft.dbmcp.core.Cancellation;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.ErrorCode;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.wire.Frames;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/** One driver process. Requests are sent one at a time. */
public final class WorkerProcess implements AutoCloseable {
    private static final Duration START = Duration.ofSeconds(30);
    private static final Duration CANCEL_GRACE = Duration.ofSeconds(5);
    private static final int KEEP_STDERR = 4000;

    private final Process process;
    private final OutputStream out;
    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, CompletableFuture<Map<String, Object>>> waiting = new ConcurrentHashMap<>();
    private final ReentrantLock turn = new ReentrantLock(true);
    private final Duration queueLimit;
    private final StringBuilder stderr = new StringBuilder();
    private volatile String broken;
    private volatile long lastUsed = System.nanoTime();

    /** The request that is running. Used to stop it from another thread. */
    private final class Running {
        private final long id;
        private final CompletableFuture<Map<String, Object>> reply;
        private volatile boolean stopped;

        private Running(long id, CompletableFuture<Map<String, Object>> reply) {
            this.id = id;
            this.reply = reply;
        }

        /** Asks for a cancellation. If the request does not stop within 5 seconds, stops the process. */
        void stop() {
            if (reply.isDone()) return;
            stopped = true;
            try {
                Frames.write(out, Map.of("type", "cancel", "target", id));
                reply.get(CANCEL_GRACE.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException | IOException e) {
                kill("The driver process was stopped because it did not respond to the cancellation");
            } catch (ExecutionException e) {
                // It has ended, so there is nothing to do.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                kill("Stopped");
            }
        }
    }

    /** work is the folder for temporary files. Each process gets its own folder inside it, which is deleted at the end. */
    public WorkerProcess(Path workerJar, Map<String, Object> hello, Map<String, Object> configure, Duration queueLimit, Path work) throws DbmcpException {
        this.queueLimit = queueLimit;
        Path temporary = temporaryFolder(work);
        Path java = Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java");
        ProcessBuilder b = new ProcessBuilder(java.toString(), "-Xmx512m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8",
                // Some drivers, such as SQLite's, use native code.
                "--enable-native-access=ALL-UNNAMED", "-Djava.io.tmpdir=" + temporary, "-cp", workerJar.toString(), "com.kuraft.dbmcp.worker.WorkerMain");
        // Do not carry over Java settings meant for other programs.
        b.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", "DISPLAY"));
        b.directory(new File(System.getProperty("user.home")));
        try {
            process = b.start();
        } catch (IOException e) {
            throw new DbmcpException(ErrorCode.DRIVER_FAILED, "The driver process could not be started: " + e.getMessage());
        }
        process.onExit().thenRun(() -> deleteTree(temporary));
        out = process.getOutputStream();
        Thread.ofVirtual().start(this::readReplies);
        Thread.ofVirtual().start(this::readStderr);
        try {
            call(hello, START);
            call(configure, START);
        } catch (DbmcpException e) {
            close();
            throw e;
        }
    }

    private static Path temporaryFolder(Path work) throws DbmcpException {
        try {
            SecureFiles.createDirectory(work);
            // Left over from a DB MCP that has already ended. The name starts with the process ID of the DB MCP that created it.
            try (Stream<Path> s = Files.list(work)) {
                for (Path p : s.toList()) {
                    String owner = p.getFileName().toString().replaceFirst("-.*", "");
                    if (owner.matches("\\d{1,18}") && ProcessHandle.of(Long.parseLong(owner)).isEmpty()) deleteTree(p);
                }
            }
            return Files.createTempDirectory(work, ProcessHandle.current().pid() + "-");
        } catch (IOException e) {
            throw new DbmcpException(ErrorCode.DRIVER_FAILED, "The folder for temporary files could not be created: " + e.getMessage());
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException | java.io.UncheckedIOException e) {
            // If it is in use and cannot be deleted, it is deleted the next time.
        }
    }

    public Map<String, Object> call(Map<String, Object> request, Duration timeout) throws DbmcpException {
        return call(request, timeout, new Cancellation(), () -> {});
    }

    /** Runs one request and waits for the reply. Cancels it if it takes too long. started is called when the request has been sent. */
    public Map<String, Object> call(Map<String, Object> request, Duration timeout, Cancellation cancellation, Runnable started) throws DbmcpException {
        try {
            if (!turn.tryLock(queueLimit.toMillis(), TimeUnit.MILLISECONDS))
                throw new DbmcpException(ErrorCode.BUSY, "Its turn did not come (" + queueLimit.toSeconds() + " seconds)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DbmcpException(ErrorCode.CANCELLED, "Stopped while waiting");
        }
        try {
            return callNow(request, timeout, cancellation, started);
        } finally {
            lastUsed = System.nanoTime();
            turn.unlock();
        }
    }

    private Map<String, Object> callNow(Map<String, Object> request, Duration timeout, Cancellation cancellation, Runnable started) throws DbmcpException {
        long id = ids.incrementAndGet();
        CompletableFuture<Map<String, Object>> reply = new CompletableFuture<>();
        waiting.put(id, reply);
        Running running = new Running(id, reply);
        try {
            if (!isAlive()) throw brokenError();
            Map<String, Object> message = new LinkedHashMap<>(request);
            message.put("id", id);
            // If it was stopped while waiting for its turn, do not send it.
            cancellation.check();
            Frames.write(out, message);
            started.run();
            cancellation.onCancel(running::stop);
            Map<String, Object> r;
            boolean timedOut = false;
            try {
                r = reply.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                timedOut = !running.stopped;
                running.stop();
                if (!reply.isDone() || reply.isCompletedExceptionally())
                    throw timedOut ? timeout(timeout) : new DbmcpException(ErrorCode.CANCELLED, "Stopped");
                r = reply.join();
            }
            if (!"error".equals(r.get("type"))) return r;
            if ("CANCELLED".equals(r.get("code")))
                throw timedOut ? timeout(timeout) : new DbmcpException(ErrorCode.CANCELLED, "Stopped");
            throw new DbmcpException(ErrorCode.valueOf((String) r.get("code")), (String) r.get("message"), null,
                    (String) r.get("sqlState"), (Integer) r.get("vendorCode"));
        } catch (IOException | ExecutionException e) {
            if (running.stopped) throw new DbmcpException(ErrorCode.CANCELLED, "Stopped");
            throw brokenError();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running.stop();
            throw new DbmcpException(ErrorCode.CANCELLED, "Stopped");
        } finally {
            waiting.remove(id);
        }
    }

    private static DbmcpException timeout(Duration limit) {
        return new DbmcpException(ErrorCode.TIMEOUT, "It took longer than the time limit (" + limit.toSeconds() + " seconds), so a cancellation was requested");
    }

    private DbmcpException brokenError() {
        String why = broken == null ? "The driver process ended" : broken;
        if (!process.isAlive() && process.exitValue() == 3) why = "The result was too large, and the driver process ran out of memory. Read fewer columns or rows";
        return new DbmcpException(ErrorCode.DRIVER_FAILED, why);
    }

    private void readReplies() {
        String why = null;
        try (InputStream in = new BufferedInputStream(process.getInputStream())) {
            for (Map<String, Object> m; (m = Frames.read(in)) != null; ) {
                CompletableFuture<Map<String, Object>> reply = waiting.get(((Number) m.getOrDefault("id", -1)).longValue());
                if (reply != null) reply.complete(m);
            }
        } catch (IOException | ClassCastException e) {
            why = "The messages from the driver process could not be read: " + e.getMessage();
        }
        kill(why);
    }

    private void readStderr() {
        try (InputStream in = process.getErrorStream()) {
            byte[] buffer = new byte[2000];
            for (int n; (n = in.read(buffer)) > 0; ) {
                synchronized (stderr) {
                    stderr.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
                    if (stderr.length() > KEEP_STDERR) stderr.delete(0, stderr.length() - KEEP_STDERR);
                }
            }
        } catch (IOException e) {
            // The process ended.
        }
    }

    /** The end of the driver's extra output. Used only for investigation and never returned to the AI. */
    public String stderrTail() {
        synchronized (stderr) { return stderr.toString(); }
    }

    private void kill(String why) {
        if (broken == null) broken = why;
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS); // To get the exit code
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        IOException e = new IOException("Ended");
        waiting.values().forEach(f -> f.completeExceptionally(e));
    }

    public boolean isAlive() { return broken == null && process.isAlive(); }

    public boolean isIdle(Duration limit) {
        return !turn.isLocked() && System.nanoTime() - lastUsed > limit.toNanos();
    }

    /** The process ends by itself when standard input is closed. */
    @Override public void close() {
        try {
            out.close();
        } catch (IOException e) {
            process.destroyForcibly();
        }
    }
}
