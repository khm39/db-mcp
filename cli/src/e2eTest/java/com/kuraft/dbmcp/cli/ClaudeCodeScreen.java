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

/** tmuxの中で動く、本物のClaude Code。人のように画面を読み、キーを打つ。 */
final class ClaudeCodeScreen implements AutoCloseable {
    /** 確認フォームの選択肢。画面に並ぶ順。 */
    enum Choice { ONCE, SESSION, DENY }

    /** 利用者が自分で使っているtmuxとは分ける。 */
    private static final String SOCKET = "db-mcp-e2e-" + ProcessHandle.current().pid();

    /** project で claude を始め、打てるようになるまで待つ。 */
    ClaudeCodeScreen(Map<String, String> environment, Path project) throws Exception {
        List<String> command = new ArrayList<>(List.of("-f", "/dev/null", "new-session", "-d", "-x", "130", "-y", "45", "-c", project.toString(), "env", "-i"));
        environment.forEach((name, value) -> command.add(name + "=" + value));
        command.add("claude");
        tmux(command.toArray(String[]::new));
        try {
            until("Claude Codeが始まる", () -> text().contains("❯"));
        } catch (Throwable e) {
            close();
            throw e;
        }
        Thread.sleep(2000); // 入力欄は、MCPサーバーにつながる前から出ている
    }

    private static String tmux(String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("tmux", "-L", SOCKET));
        command.addAll(List.of(arguments));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new IOException("tmuxが失敗した: " + output);
        return output;
    }

    /** 今の画面。 */
    String text() throws IOException, InterruptedException { return tmux("capture-pane", "-p"); }

    /** 待っても成り立たなければ、そのときの画面を見せる。 */
    void until(String what, Callable<Boolean> condition) throws Exception {
        try {
            Await.until(what, condition);
        } catch (AssertionError e) {
            throw new AssertionError(e.getMessage() + "\n----\n" + text(), e);
        }
    }

    /** 続けて打つと取りこぼされるので、1つずつ間を空ける。 */
    void keys(String... names) throws Exception {
        for (String name : names) {
            tmux("send-keys", name);
            Thread.sleep(500);
        }
    }

    /** 入力欄に打って送る。 */
    void say(String text) throws Exception {
        tmux("send-keys", "-l", text);
        Thread.sleep(500);
        keys("Enter");
    }

    boolean form() throws Exception { return text().contains("この操作を許可しますか"); }

    /** フォームが出るのを待って答え、答える前の画面を返す。 */
    String answer(Choice choice) throws Exception {
        until("フォームが出る", this::form);
        Thread.sleep(700);
        String shown = text();
        // 描かれた直後のキーは、取りこぼされることがある
        for (int i = 0; i < 3 && !text().contains("◯ 拒否"); i++) keys("Right");
        keys(Collections.nCopies(choice.ordinal(), "Down").toArray(String[]::new));
        keys("Enter");
        until("Acceptに移る", () -> text().contains("❯ Accept"));
        keys("Enter");
        return shown;
    }

    /** Claude Codeと、それが始めたMCPサーバーが終わるまで待つ。動いているうちは、ホームのフォルダに書くことがある。 */
    @Override public void close() throws Exception {
        long pid = Long.parseLong(tmux("display-message", "-p", "#{pane_pid}").strip());
        List<ProcessHandle> processes = ProcessHandle.of(pid).stream().flatMap(p -> Stream.concat(Stream.of(p), p.descendants())).toList();
        tmux("kill-server");
        Await.until("Claude Codeが終わる", () -> processes.stream().noneMatch(ProcessHandle::isAlive));
    }
}
