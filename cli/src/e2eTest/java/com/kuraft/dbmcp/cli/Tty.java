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

/** Runs a command in a terminal, and reads the screen and answers like a person. */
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
            // When the command ends, the terminal can no longer be read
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

    /** Waits until this text appears after the place found last. */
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
            if (ended || left <= 0) throw new AssertionError("Did not appear: " + pattern + "\n----\n" + screen);
            wait(left);
        }
    }

    /** Waits for the question and types the answer. */
    void answer(String question, String reply) throws Exception {
        expect(question);
        process.getOutputStream().write((reply + "\n").getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().flush();
    }

    /** Chooses the line with this text from the numbered options. */
    void choose(String option) throws Exception {
        String number = expect("(\\d+)\\. " + option).group(1);
        answer("Number: ", number);
    }

    /** Waits for the end and returns everything that appeared on the screen. */
    String finish(int exit) throws Exception {
        if (!process.waitFor(PATIENCE.toSeconds(), TimeUnit.SECONDS)) throw new AssertionError("Does not end\n----\n" + text());
        reader.join(PATIENCE);
        if (process.exitValue() != exit) throw new AssertionError("The exit code is " + process.exitValue() + "\n----\n" + text());
        return text();
    }

    synchronized String text() { return screen.toString(); }

    @Override public void close() { process.destroyForcibly(); }
}
