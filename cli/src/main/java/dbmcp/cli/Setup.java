package dbmcp.cli;

import dbmcp.cli.ClaudeSettings.UnusableException;
import dbmcp.cli.Terminal.Stop;
import dbmcp.core.config.Home;
import dbmcp.core.config.SecureFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** dbmcp setup。プログラムを ~/.dbmcp に置き、Claude Codeへの登録、権限のルール、フックをまとめて設定する。 */
final class Setup {
    private static final boolean WINDOWS = java.io.File.separatorChar == '\\';

    private final Home home;
    private final Path userHome;
    private final Path claudeDir;
    private final Path claudeJson;
    private final Path runningJar;

    Setup(Home home, Map<String, String> env, Path userHome, Path runningJar) {
        this.home = home;
        this.userHome = userHome;
        this.runningJar = runningJar;
        String other = env.get("CLAUDE_CONFIG_DIR");
        this.claudeDir = other == null || other.isBlank() ? userHome.resolve(".claude") : Path.of(other);
        this.claudeJson = other == null || other.isBlank() ? userHome.resolve(".claude.json") : claudeDir.resolve(".claude.json");
    }

    enum Registration { MISSING, OK, OTHER }

    // ---- 確認 ----

    /** 足りないものがなければ true。何も書かない。 */
    boolean check(Consumer<String> out) throws IOException {
        boolean ok = true;
        if (Files.isRegularFile(app()) && Files.isRegularFile(script())) out.accept("✓ プログラムは " + home.display(home.root()) + " にあります");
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
                out.accept("✗ dbmcp という名前で、別のサーバーが登録されています");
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
        return ok;
    }

    /** フックが止められていると、「このセッション中は許可」を使えない。 */
    private List<String> hookWarnings() throws IOException {
        List<String> r = new ArrayList<>();
        String effect = "。「このセッション中は許可」は選べず、毎回の確認になります";
        try {
            if (settings(read()).hooksDisabled()) r.add("Claude Codeのフックが、disableAllHooks で止められています" + effect);
        } catch (UnusableException e) {
            // 読めないことは、別に知らせている。
        }
        String os = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT);
        Path managed = WINDOWS ? Path.of("C:\\Program Files\\ClaudeCode\\managed-settings.json")
                : os.contains("mac") ? Path.of("/Library/Application Support/ClaudeCode/managed-settings.json") : Path.of("/etc/claude-code/managed-settings.json");
        try {
            if (Files.isReadable(managed)) {
                JsonNode n = JsonMapper.shared().readTree(Files.readAllBytes(managed));
                if (n.path("disableAllHooks").asBoolean(false) || n.path("allowManagedHooksOnly").asBoolean(false))
                    r.add("組織の設定（" + managed + "）で、フックが止められています" + effect);
            }
        } catch (JacksonException e) {
            r.add("組織の設定を読めません: " + managed);
        }
        return r;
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
        if (r == Registration.OTHER) throw new Stop("dbmcp という名前で、別のサーバーがClaude Codeに登録されています。何も書いていません。\n先に claude mcp remove dbmcp で外してください");
        boolean copy = runningJar != null && !(Files.isRegularFile(app()) && Files.isSameFile(app(), runningJar));

        t.print("次のことを行います。");
        if (copy) t.print("  プログラムを " + home.display(home.root()) + " に置く（" + home.display(script()) + "）");
        if (r == Registration.MISSING) t.print("  Claude Codeに登録する: " + String.join(" ", registerCommand()));
        if (!s.changes.isEmpty()) {
            t.print("  " + display(settingsFile()) + " に足す（控えを同じフォルダに取ります）:");
            s.changes.forEach(c -> t.print("    " + c));
        }
        if (!copy && r == Registration.OK && s.changes.isEmpty()) {
            t.print("  変えるものはありません。設定は済んでいます。");
            hookWarnings().forEach(w -> t.print("! " + w));
            return;
        }
        if (!t.confirm("行いますか", true)) throw new Stop("やめました。何も書いていません");

        home.create();
        if (copy) copyProgram();
        if (!s.changes.isEmpty()) writeSettings(before, s.text(), t);
        if (r == Registration.MISSING) {
            if (!run(registerCommand())) t.print("! claude コマンドを実行できませんでした。次のコマンドを自分で打ってください:\n  " + String.join(" ", registerCommand()));
        }
        t.print("");
        if (check(t::print)) t.print("終わりました。開いているClaude Codeは、開き直すと使えます。\n次は " + home.display(script()) + " connection add で接続先を追加してください。");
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
            t.print("Claude Codeに、dbmcpの設定はありません");
            return;
        }
        t.print("次のものを外します。接続先とパスワード（" + home.display(home.root()) + "）は残します。");
        if (registered) t.print("  Claude Codeへの登録");
        s.changes.forEach(c -> t.print("    " + c));
        if (!t.confirm("行いますか", false)) throw new Stop("やめました。何も書いていません");
        if (!s.changes.isEmpty()) writeSettings(before, s.text(), t);
        List<String> command = claude("mcp", "remove", "--scope", "user", "dbmcp");
        if (registered && !run(command)) t.print("! claude コマンドを実行できませんでした。次のコマンドを自分で打ってください:\n  " + String.join(" ", command));
        t.print("外しました");
    }

    // ---- プログラムの置き場所 ----

    private Path app() { return home.app().resolve("dbmcp.jar"); }

    Path script() { return home.bin().resolve(WINDOWS ? "dbmcp.cmd" : "dbmcp"); }

    private void copyProgram() throws IOException {
        Path temp = Files.createTempFile(home.app(), "dbmcp", ".tmp");
        try {
            Files.copy(runningJar, temp, StandardCopyOption.REPLACE_EXISTING);
            SecureFiles.restrict(temp, false);
            Files.move(temp, app(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new Stop("プログラムを置き換えられません。Claude Codeを閉じてから、もう一度実行してください: " + e.getMessage());
        } finally {
            Files.deleteIfExists(temp);
        }
        String java = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
        SecureFiles.write(script(), WINDOWS ? windowsScript(java) : unixScript(java));
        if (Files.getFileAttributeView(script(), PosixFileAttributeView.class) != null)
            Files.setPosixFilePermissions(script(), PosixFilePermissions.fromString("rwx------"));
    }

    static final List<String> JAVA_OPTIONS = List.of("-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx512m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-Djava.awt.headless=true");

    /** 入れたときのJavaがなくなっていたら、PATHのJavaを使う。 */
    private static String unixScript(String java) {
        return """
            #!/bin/sh
            java='%s'
            [ -x "$java" ] || java=java
            dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
            exec "$java" %s -jar "$dir/app/dbmcp.jar" "$@"
            """.formatted(java.replace("'", "'\\''"), String.join(" ", JAVA_OPTIONS));
    }

    private static String windowsScript(String java) {
        // 端末の文字コードに合わせて出力させるため、stdout.encoding は serve のときだけ登録側で指定する。
        String options = String.join(" ", JAVA_OPTIONS.stream().filter(o -> !o.startsWith("-Dstd")).toList());
        return "@echo off\r\nset \"DBMCP_JAVA=" + java + "\"\r\nif not exist \"%DBMCP_JAVA%\" set \"DBMCP_JAVA=java\"\r\n"
                + "\"%DBMCP_JAVA%\" " + options + " -jar \"%~dp0..\\app\\dbmcp.jar\" %*\r\n";
    }

    // ---- Claude Codeへの登録 ----

    /** Claude Codeが起動するコマンド。Windowsでは .cmd を直接起動できないので、Javaを直接呼ぶ。 */
    private List<String> serveCommand() {
        if (!WINDOWS) return List.of(script().toString(), "serve");
        List<String> c = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString()));
        c.addAll(JAVA_OPTIONS);
        c.addAll(List.of("-jar", app().toString(), "serve"));
        return c;
    }

    private List<String> registerCommand() {
        List<String> c = claude("mcp", "add", "--scope", "user", "dbmcp", "--");
        c.addAll(serveCommand());
        return c;
    }

    private static List<String> claude(String... args) {
        List<String> c = new ArrayList<>(WINDOWS ? List.of("cmd", "/c", "claude") : List.of("claude"));
        c.addAll(Arrays.asList(args));
        return c;
    }

    /** 利用者全体への登録を読むだけ。書くのは claude コマンドに任せる。 */
    Registration registration() throws IOException {
        if (!Files.exists(claudeJson)) return Registration.MISSING;
        try {
            JsonNode n = JsonMapper.shared().readTree(Files.readAllBytes(claudeJson)).path("mcpServers").path("dbmcp");
            if (n.isMissingNode()) return Registration.MISSING;
            String command = n.path("command").asString("");
            List<String> all = new ArrayList<>(List.of(command));
            n.path("args").forEach(a -> all.add(a.asString("")));
            boolean ours = all.contains("serve") && all.stream().anyMatch(a -> a.equals(script().toString()) || a.equals(app().toString()));
            return ours ? Registration.OK : Registration.OTHER;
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
            Path backup = file.resolveSibling("settings.json.dbmcp-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".bak");
            Files.copy(file, backup, StandardCopyOption.COPY_ATTRIBUTES);
            t.print("控え: " + display(backup));
            if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) permissions = Files.getPosixFilePermissions(file);
        }
        SecureFiles.write(file, after);
        if (permissions != null) Files.setPosixFilePermissions(file, permissions);
    }

    private String display(Path p) { return p.startsWith(userHome) ? "~/" + userHome.relativize(p).toString().replace('\\', '/') : p.toString(); }
}
