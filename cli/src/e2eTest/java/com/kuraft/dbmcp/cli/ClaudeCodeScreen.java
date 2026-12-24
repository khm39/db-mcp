package com.kuraft.dbmcp.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

/** The real Claude Code running in tmux. Reads the screen and types keys like a person. */
final class ClaudeCodeScreen implements AutoCloseable {
    /** The choices in the confirmation form, in the order on the screen. */
    enum Choice { ONCE, SESSION, DENY }

    /** Kept apart from any tmux that the user runs. */
    private static final String SOCKET = "db-mcp-e2e-" + ProcessHandle.current().pid();

    /** Starts claude in project and waits until it accepts typing. */
    ClaudeCodeScreen(Map<String, String> environment, Path project) throws Exception {
        List<String> command = new ArrayList<>(List.of("-f", "/dev/null", "new-session", "-d", "-x", "130", "-y", "45", "-c", project.toString(), "env", "-i"));
        environment.forEach((name, value) -> command.add(name + "=" + value));
        command.add("claude");
        tmux(command.toArray(String[]::new));
        try {
            until("Claude Code starts", () -> text().contains("❯"));
        } catch (Throwable e) {
            close();
            throw e;
        }
        Thread.sleep(2000); // The input field appears before the MCP server is connected
    }

    private static String tmux(String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("tmux", "-L", SOCKET));
        command.addAll(List.of(arguments));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IOException("tmux failed: " + output);
        return output;
    }

    /** The current screen. */
    String text() throws IOException, InterruptedException { return tmux("capture-pane", "-p"); }

    /** If the condition still does not hold after waiting, shows the screen at that time. */
    void until(String what, Callable<Boolean> condition) throws Exception {
        try {
            Await.until(what, condition);
        } catch (AssertionError e) {
            throw new AssertionError(e.getMessage() + "\n----\n" + text(), e);
        }
    }

    /** Keys typed too quickly are lost, so leaves time between them. */
    void keys(String... names) throws Exception {
        for (String name : names) {
            tmux("send-keys", name);
            Thread.sleep(500);
        }
    }

    /** Types into the input field and sends it. */
    void say(String text) throws Exception {
        tmux("send-keys", "-l", text);
        Thread.sleep(500);
        keys("Enter");
    }

    boolean form() throws Exception { return text().contains("Allow this operation?"); }

    /** Waits for the form, answers it, and returns the screen before the answer. */
    String answer(Choice choice) throws Exception {
        until("the form appears", this::form);
        Thread.sleep(700);
        String shown = text();
        // Keys pressed right after the form is drawn can be lost
        for (int i = 0; i < 3 && !text().contains("◯ Deny"); i++) keys("Right");
        keys(Collections.nCopies(choice.ordinal(), "Down").toArray(String[]::new));
        keys("Enter");
        until("the focus moves to Accept", () -> text().contains("❯ Accept"));
        keys("Enter");
        return shown;
    }

    /** Waits until Claude Code and the MCP servers it started have ended. While they run, they can write to the home folder. */
    @Override public void close() throws Exception {
        long pid = Long.parseLong(tmux("display-message", "-p", "#{pane_pid}").strip());
        List<ProcessHandle> processes = ProcessHandle.of(pid).stream().flatMap(p -> Stream.concat(Stream.of(p), p.descendants())).toList();
        tmux("kill-server");
        Await.until("Claude Code ends", () -> processes.stream().noneMatch(ProcessHandle::isAlive));
    }
}
