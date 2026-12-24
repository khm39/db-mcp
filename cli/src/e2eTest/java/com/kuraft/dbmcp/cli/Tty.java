package com.kuraft.dbmcp.cli;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 端末でコマンドを動かし、人のように画面を読んで答える。 */
final class Tty implements AutoCloseable {
    private static final Duration PATIENCE = Duration.ofSeconds(60);

    private final PtyProcess process;
    private final Thread reader;
    private final StringBuilder screen = new StringBuilder();
    private int seen;
    private boolean ended;

    Tty(List<String> command, Map<String, String> environment) throws IOException {
        process = new PtyProcessBuilder(command.toArray(String[]::new)).setEnvironment(environment).setRedirectErrorStream(true).start();
        reader = Thread.ofVirtual().start(this::read);
    }

    private void read() {
        char[] buffer = new char[8192];
        try (Reader in = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
            for (int n; (n = in.read(buffer)) >= 0; ) append(new String(buffer, 0, n));
        } catch (IOException e) {
            // コマンドが終わると、端末は読めなくなる
        }
        synchronized (this) {
            ended = true;
            notifyAll();
        }
    }

    private synchronized void append(String text) {
        screen.append(text.replace("\r", ""));
        notifyAll();
    }

    /** 前に見つけた所より後に、その文が出るまで待つ。 */
    synchronized MatchResult expect(String pattern) throws InterruptedException {
        long end = System.nanoTime() + PATIENCE.toNanos();
        Matcher m = Pattern.compile(pattern).matcher(screen);
        while (true) {
            m.reset();
            if (m.find(seen)) {
                MatchResult found = m.toMatchResult();
                seen = found.end();
                return found;
            }
            long left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
            if (ended || left <= 0) throw new AssertionError("出てこない: " + pattern + "\n----\n" + screen);
            wait(left);
        }
    }

    /** 尋ねられるのを待って、答えを打つ。 */
    void answer(String question, String reply) throws Exception {
        expect(question);
        process.getOutputStream().write((reply + "\n").getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().flush();
    }

    /** 番号の付いた選択肢から、その文の行を選ぶ。 */
    void choose(String option) throws Exception {
        String number = expect("(\\d+)\\. " + option).group(1);
        answer("番号: ", number);
    }

    /** 終わるまで待ち、画面に出た全部を返す。 */
    String finish(int exit) throws Exception {
        if (!process.waitFor(PATIENCE.toSeconds(), TimeUnit.SECONDS)) throw new AssertionError("終わらない\n----\n" + text());
        reader.join(PATIENCE);
        if (process.exitValue() != exit) throw new AssertionError("終了コードが " + process.exitValue() + "\n----\n" + text());
        return text();
    }

    synchronized String text() { return screen.toString(); }

    @Override public void close() { process.destroyForcibly(); }
}
