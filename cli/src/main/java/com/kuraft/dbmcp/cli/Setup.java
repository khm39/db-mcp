package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.ClaudeSettings.UnusableException;
import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

/** db-mcp setup。プログラムを ~/.db-mcp に置き、Claude Codeへの登録、権限のルール、フックをまとめて設定する。 */
final class Setup {
    /** 組織が配る設定。ほかのどの設定よりも優先される。 */
    private static final Path MANAGED = Path.of(Program.WINDOWS ? "C:\\Program Files\\ClaudeCode\\managed-settings.json"
            : System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac") ? "/Library/Application Support/ClaudeCode/managed-settings.json"
            : "/etc/claude-code/managed-settings.json");

    private final Home home;
    private final Path userHome;
    private final Path claudeDir;
    private final Path claudeJson;
    private final Program program;

    Setup(Home home, Map<String, String> env, Path userHome, Path runningJar) {
        this.home = home;
        this.userHome = userHome;
        this.program = new Program(home, runningJar);
        String other = env.get("CLAUDE_CONFIG_DIR");
        this.claudeDir = other == null || other.isBlank() ? userHome.resolve(".claude") : Path.of(other);
        this.claudeJson = other == null || other.isBlank() ? userHome.resolve(".claude.json") : claudeDir.resolve(".claude.json");
    }

    enum Registration { MISSING, OK, OTHER }

    // ---- 確認 ----

    /** 足りないものがなければ true。何も書かない。 */
    boolean check(Consumer<String> out) throws IOException {
        boolean ok = true;
        if (program.installed()) out.accept("✓ プログラムは " + home.display(home.root()) + " にあります");
        else {
            ok = false;
            out.accept("✗ プログラムが " + home.display(home.root()) + " に入っていません");
        }
        switch (registration()) {
            case OK -> out.accept("✓ Claude Codeに登録されています");
            case MISSING -> {
                ok = false;
                out.accept("✗ Claude Codeに登録されていません");
            }
            case OTHER -> {
                ok = false;
                out.accept("✗ db-mcp という名前で、別のサーバーが登録されています");
            }
        }
        try {
            ClaudeSettings s = settings(read());
            s.add();
            if (s.changes.isEmpty()) out.accept("✓ 権限のルールとフックは設定されています");
            else {
                ok = false;
                out.accept("✗ " + display(settingsFile()) + " に足りないものがあります");
                s.changes.forEach(c -> out.accept("    " + c));
            }
        } catch (UnusableException e) {
            ok = false;
            out.accept("✗ " + display(settingsFile()) + " を読めません: " + e.getMessage());
        }
        for (String w : hookWarnings()) {
            ok = false;
            out.accept("! " + w);
        }
        sandboxAdvice().forEach(out);
        return ok;
    }

    /** フックが止められていると、「このセッション中は許可」を使えない。 */
    private List<String> hookWarnings() throws IOException {
        List<String> r = new ArrayList<>();
        String effect = "。「このセッション中は許可」は選べず、毎回の確認になります";
        if (parsed(settingsFile()).path("disableAllHooks").asBoolean(false)) r.add("Claude Codeのフックが、disableAllHooks で止められています" + effect);
        JsonNode managed = parsed(MANAGED);
        if (managed.path("disableAllHooks").asBoolean(false) || managed.path("allowManagedHooksOnly").asBoolean(false))
            r.add("組織の設定（" + MANAGED + "）で、フックが止められています" + effect);
        return r;
    }

    private List<String> sandboxAdvice() throws IOException {
        return Sandbox.advice(List.of(parsed(MANAGED), parsed(settingsFile())), display(settingsFile()));
    }

    /** ファイルがないか読めなければ、何も書いていないものとして扱う。 */
    private static JsonNode parsed(Path file) throws IOException {
        try {
            return Files.isReadable(file) ? JsonMapper.shared().readTree(Files.readAllBytes(file)) : MissingNode.getInstance();
        } catch (JacksonException e) {
            return MissingNode.getInstance();
        }
    }

    // ---- 設定と取り消し ----

    void install(Terminal t) throws IOException {
        byte[] before = read();
        ClaudeSettings s;
        try {
            s = settings(before);
            s.add();
        } catch (UnusableException e) {
            throw new Stop(display(settingsFile()) + " を直せないので、何も書いていません: " + e.getMessage());
        }
        Registration r = registration();
        if (r == Registration.OTHER) throw new Stop("db-mcp という名前で、別のサーバーがClaude Codeに登録されています。何も書いていません。\n先に claude mcp remove db-mcp で外してください");
        boolean copy = program.needsCopy();

        t.print("次のことを行います。");
        if (copy) t.print("  プログラムを " + home.display(home.root()) + " に置く（" + home.display(program.script()) + "）");
        if (r == Registration.MISSING) t.print("  Claude Codeに登録する: " + String.join(" ", registerCommand()));
        if (!s.changes.isEmpty()) {
            t.print("  " + display(settingsFile()) + " に足す（控えを同じフォルダに取ります）:");
            s.changes.forEach(c -> t.print("    " + c));
        }
        if (!copy && r == Registration.OK && s.changes.isEmpty()) {
            t.print("  変えるものはありません。設定は済んでいます。");
            hookWarnings().forEach(w -> t.print("! " + w));
            sandboxAdvice().forEach(t::print);
            return;
        }
        if (!t.confirm("行いますか", true)) throw new Stop("やめました。何も書いていません");

        home.create();
        if (copy) program.copy();
        if (!s.changes.isEmpty()) writeSettings(before, s.text(), t);
        if (r == Registration.MISSING) {
            if (!run(registerCommand())) t.print("! claude コマンドを実行できませんでした。次のコマンドを自分で打ってください:\n  " + String.join(" ", registerCommand()));
        }
        t.print("");
        if (check(t::print)) t.print("終わりました。開いているClaude Codeは、開き直すと使えます。\n次は " + home.display(program.script()) + " connection add で接続先を追加してください。");
    }

    void remove(Terminal t) throws IOException {
        byte[] before = read();
        ClaudeSettings s;
        try {
            s = settings(before);
            s.remove();
        } catch (UnusableException e) {
            throw new Stop(display(settingsFile()) + " を直せないので、何も書いていません: " + e.getMessage());
        }
        boolean registered = registration() == Registration.OK;
        if (s.changes.isEmpty() && !registered) {
            t.print("Claude Codeに、DB MCPの設定はありません");
            return;
        }
        t.print("次のものを外します。接続先とパスワード（" + home.display(home.root()) + "）は残します。");
        if (registered) t.print("  Claude Codeへの登録");
        s.changes.forEach(c -> t.print("    " + c));
        if (!t.confirm("行いますか", false)) throw new Stop("やめました。何も書いていません");
        if (!s.changes.isEmpty()) writeSettings(before, s.text(), t);
        List<String> command = claude("mcp", "remove", "--scope", "user", "db-mcp");
        if (registered && !run(command)) t.print("! claude コマンドを実行できませんでした。次のコマンドを自分で打ってください:\n  " + String.join(" ", command));
        t.print("外しました");
    }

    // ---- Claude Codeへの登録 ----

    private List<String> registerCommand() {
        List<String> c = claude("mcp", "add", "--scope", "user", "db-mcp", "--");
        c.addAll(program.serveCommand());
        return c;
    }

    private static List<String> claude(String... args) {
        List<String> c = new ArrayList<>(Program.WINDOWS ? List.of("cmd", "/c", "claude") : List.of("claude"));
        c.addAll(Arrays.asList(args));
        return c;
    }

    /** 利用者全体への登録を読むだけ。書くのは claude コマンドに任せる。 */
    Registration registration() throws IOException {
        if (!Files.exists(claudeJson)) return Registration.MISSING;
        try {
            JsonNode n = JsonMapper.shared().readTree(Files.readAllBytes(claudeJson)).path("mcpServers").path("db-mcp");
            if (n.isMissingNode()) return Registration.MISSING;
            String command = n.path("command").asString("");
            List<String> all = new ArrayList<>(List.of(command));
            n.path("args").forEach(a -> all.add(a.asString("")));
            return program.isServeCommand(all) ? Registration.OK : Registration.OTHER;
        } catch (JacksonException e) {
            throw new Stop(display(claudeJson) + " を読めないので、登録を確かめられません。何も書いていません");
        }
    }

    private boolean run(List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            p.getOutputStream().close();
            Thread.ofVirtual().start(() -> {
                try {
                    p.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
                } catch (IOException e) {
                    // 終わった。
                }
            });
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ---- settings.json ----

    private Path settingsFile() { return claudeDir.resolve("settings.json"); }

    private byte[] read() throws IOException { return Files.exists(settingsFile()) ? Files.readAllBytes(settingsFile()) : null; }

    private ClaudeSettings settings(byte[] content) throws UnusableException {
        String rule = home.root().startsWith(userHome) ? "~/" + userHome.relativize(home.root()).toString().replace('\\', '/')
                : "//" + home.root().toString().replace('\\', '/').replaceFirst("^/", "");
        return new ClaudeSettings(content == null ? null : new String(content, StandardCharsets.UTF_8), rule);
    }

    private void writeSettings(byte[] before, String after, Terminal t) throws IOException {
        // 別の場所への書き込みにならないように、リンクなら本物のほうを書き換える。
        Path file = Files.exists(settingsFile()) ? settingsFile().toRealPath() : settingsFile();
        if (!Arrays.equals(before, read())) throw new Stop("確認の間に、ほかのプログラムが " + display(settingsFile()) + " を書き換えました。何も書いていません。もう一度実行してください");
        Files.createDirectories(file.getParent());
        Set<PosixFilePermission> permissions = null;
        if (before != null) {
            Path backup = file.resolveSibling("settings.json.db-mcp-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".bak");
            Files.copy(file, backup, StandardCopyOption.COPY_ATTRIBUTES);
            t.print("控え: " + display(backup));
            if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) permissions = Files.getPosixFilePermissions(file);
        }
        SecureFiles.write(file, after);
        if (permissions != null) Files.setPosixFilePermissions(file, permissions);
    }

    private String display(Path p) { return p.startsWith(userHome) ? "~/" + userHome.relativize(p).toString().replace('\\', '/') : p.toString(); }
}
