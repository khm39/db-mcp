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

/** ドライバ用プロセス1つ。依頼は1件ずつ送る。 */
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

    /** 実行中の1件。別のスレッドから止めるために使う。 */
    private final class Running {
        private final long id;
        private final CompletableFuture<Map<String, Object>> reply;
        private volatile boolean stopped;

        private Running(long id, CompletableFuture<Map<String, Object>> reply) {
            this.id = id;
            this.reply = reply;
        }

        /** 取り消しを頼む。5秒で止まらなければプロセスを止める。 */
        void stop() {
            if (reply.isDone()) return;
            stopped = true;
            try {
                Frames.write(out, Map.of("type", "cancel", "target", id));
                reply.get(CANCEL_GRACE.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException | IOException e) {
                kill("取り消しに応じないため、ドライバ用プロセスを止めました");
            } catch (ExecutionException e) {
                // 終わっているので、することはない。
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                kill("止められました");
            }
        }
    }

    /** work は、一時ファイルを置くフォルダ。この中にプロセスごとのフォルダを作り、終わったら消す。 */
    public WorkerProcess(Path workerJar, Map<String, Object> hello, Map<String, Object> configure, Duration queueLimit, Path work) throws DbmcpException {
        this.queueLimit = queueLimit;
        Path temporary = temporaryFolder(work);
        Path java = Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java");
        ProcessBuilder b = new ProcessBuilder(java.toString(), "-Xmx512m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8",
                // SQLiteのように、C言語の部品を使うドライバがある。
                "--enable-native-access=ALL-UNNAMED", "-Djava.io.tmpdir=" + temporary, "-cp", workerJar.toString(), "com.kuraft.dbmcp.worker.WorkerMain");
        // ほかのプログラム向けのJavaの設定を持ち込まない。
        b.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", "DISPLAY"));
        b.directory(new File(System.getProperty("user.home")));
        try {
            process = b.start();
        } catch (IOException e) {
            throw new DbmcpException(ErrorCode.DRIVER_FAILED, "ドライバ用プロセスを起動できません: " + e.getMessage());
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
            // 先に終わったDB MCPの残り。名前の頭に、作ったDB MCPのプロセス番号を入れてある。
            try (Stream<Path> s = Files.list(work)) {
                for (Path p : s.toList()) {
                    String owner = p.getFileName().toString().replaceFirst("-.*", "");
                    if (owner.matches("\\d{1,18}") && ProcessHandle.of(Long.parseLong(owner)).isEmpty()) deleteTree(p);
                }
            }
            return Files.createTempDirectory(work, ProcessHandle.current().pid() + "-");
        } catch (IOException e) {
            throw new DbmcpException(ErrorCode.DRIVER_FAILED, "一時ファイルの置き場所を作れません: " + e.getMessage());
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException | java.io.UncheckedIOException e) {
            // 使用中で消せなければ、次の機会に消す。
        }
    }

    public Map<String, Object> call(Map<String, Object> request, Duration timeout) throws DbmcpException {
        return call(request, timeout, new Cancellation(), () -> {});
    }

    /** 1件を実行して答えを待つ。時間を超えたら取り消す。started は、依頼を送ったときに呼ぶ。 */
    public Map<String, Object> call(Map<String, Object> request, Duration timeout, Cancellation cancellation, Runnable started) throws DbmcpException {
        try {
            if (!turn.tryLock(queueLimit.toMillis(), TimeUnit.MILLISECONDS))
                throw new DbmcpException(ErrorCode.BUSY, "順番が回ってきませんでした（" + queueLimit.toSeconds() + "秒）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DbmcpException(ErrorCode.CANCELLED, "待っている間に止められました");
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
            // 順番を待つ間に止められていたら、送らない。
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
                    throw timedOut ? timeout(timeout) : new DbmcpException(ErrorCode.CANCELLED, "止めました");
                r = reply.join();
            }
            if (!"error".equals(r.get("type"))) return r;
            if ("CANCELLED".equals(r.get("code")))
                throw timedOut ? timeout(timeout) : new DbmcpException(ErrorCode.CANCELLED, "止めました");
            throw new DbmcpException(ErrorCode.valueOf((String) r.get("code")), (String) r.get("message"), null,
                    (String) r.get("sqlState"), (Integer) r.get("vendorCode"));
        } catch (IOException | ExecutionException e) {
            if (running.stopped) throw new DbmcpException(ErrorCode.CANCELLED, "止めました");
            throw brokenError();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running.stop();
            throw new DbmcpException(ErrorCode.CANCELLED, "止めました");
        } finally {
            waiting.remove(id);
        }
    }

    private static DbmcpException timeout(Duration limit) {
        return new DbmcpException(ErrorCode.TIMEOUT, "時間の上限（" + limit.toSeconds() + "秒）を超えたので、取り消しを頼みました");
    }

    private DbmcpException brokenError() {
        String why = broken == null ? "ドライバ用プロセスが終わりました" : broken;
        if (!process.isAlive() && process.exitValue() == 3) why = "結果が大きすぎて、ドライバ用プロセスのメモリが足りなくなりました。列や行を絞ってください";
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
            why = "ドライバ用プロセスとの通信が崩れました: " + e.getMessage();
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
            // プロセスが終わった。
        }
    }

    /** ドライバの余計な出力の終わりの部分。調査だけに使い、AIには返さない。 */
    public String stderrTail() {
        synchronized (stderr) { return stderr.toString(); }
    }

    private void kill(String why) {
        if (broken == null) broken = why;
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS); // 終了コードを確かめるため
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        IOException e = new IOException("終了");
        waiting.values().forEach(f -> f.completeExceptionally(e));
    }

    public boolean isAlive() { return broken == null && process.isAlive(); }

    public boolean isIdle(Duration limit) {
        return !turn.isLocked() && System.nanoTime() - lastUsed > limit.toNanos();
    }

    /** 標準入力を閉じるとプロセスは自分で終わる。 */
    @Override public void close() {
        try {
            out.close();
        } catch (IOException e) {
            process.destroyForcibly();
        }
    }
}
