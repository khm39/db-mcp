package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import com.kuraft.dbmcp.core.config.Home;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

/** Claude Code。登録のほかに、権限のルールと、会話の番号を知らせるフックを設定する。 */
final class ClaudeCode implements App {
    /** 組織が配る設定。ほかのどの設定よりも優先される。 */
    private static final Path MANAGED = Path.of(Program.WINDOWS ? "C:\\Program Files\\ClaudeCode\\managed-settings.json"
            : System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac") ? "/Library/Application Support/ClaudeCode/managed-settings.json"
            : "/etc/claude-code/managed-settings.json");

    private final Home home;
    private final Program program;
    private final Path settings;
    /** 登録が書かれるファイル。読むだけで、書くのは claude コマンドに任せる。 */
    private final Path registrations;
    /** 権限のルールで ~/.db-mcp を表す書き方。 */
    private final String homeRule;

    ClaudeCode(Home home, Program program, Map<String, String> env, Path userHome) {
        this.home = home;
        this.program = program;
        String other = env.get("CLAUDE_CONFIG_DIR");
        boolean moved = other != null && !other.isBlank();
        Path directory = moved ? Path.of(other) : userHome.resolve(".claude");
        this.settings = directory.resolve("settings.json");
        this.registrations = moved ? directory.resolve(".claude.json") : userHome.resolve(".claude.json");
        this.homeRule = home.root().startsWith(userHome) ? "~/" + userHome.relativize(home.root()).toString().replace('\\', '/')
                : "//" + home.root().toString().replace('\\', '/').replaceFirst("^/", "");
    }

    @Override public String label() { return "Claude Code"; }

    @Override public boolean present() { return Files.exists(registrations) || Files.isDirectory(settings.getParent()); }

    @Override public Registration registration() throws IOException, UnusableException {
        return program.registration(new JsonFile(registrations).root);
    }

    @Override public Plan install() throws IOException, UnusableException { return plan(registration() == Registration.MISSING ? registerCommand() : null, "登録する: ", ClaudeSettings::add); }

    @Override public Plan remove() throws IOException, UnusableException {
        return plan(registration() == Registration.OK ? claude("mcp", "remove", "--scope", "user", Program.NAME) : null, "登録を外す: ", ClaudeSettings::remove);
    }

    private interface Edit { void apply(ClaudeSettings s) throws UnusableException; }

    /** command は claude コマンドで、要らなければ null。 */
    private Plan plan(List<String> command, String label, Edit edit) throws IOException, UnusableException {
        JsonFile file = new JsonFile(settings);
        ClaudeSettings s = new ClaudeSettings(file.root, homeRule);
        try {
            edit.apply(s);
        } catch (UnusableException e) {
            throw e.in(settings);
        }
        List<String> steps = new ArrayList<>();
        if (command != null) steps.add(label + String.join(" ", command));
        if (!s.changes.isEmpty()) {
            steps.add(home.display(settings) + " を変える（控えを同じフォルダに取ります）:");
            s.changes.forEach(c -> steps.add("  " + c));
        }
        return new Plan(steps, out -> {
            if (!s.changes.isEmpty()) file.save(out);
            if (command != null && !run(command)) out.accept("! claude コマンドを実行できませんでした。次のコマンドを自分で打ってください:\n  " + String.join(" ", command));
        });
    }

    @Override public List<String> advice() throws IOException {
        List<String> r = new ArrayList<>();
        // フックが止められていると、「このセッション中は許可」を使えない。
        String effect = "。「このセッション中は許可」は選べず、毎回の確認になります";
        JsonNode managed = parsed(MANAGED), user = parsed(settings);
        if (user.path("disableAllHooks").asBoolean(false)) r.add("! Claude Codeのフックが、disableAllHooks で止められています" + effect);
        if (managed.path("disableAllHooks").asBoolean(false) || managed.path("allowManagedHooksOnly").asBoolean(false))
            r.add("! 組織の設定（" + MANAGED + "）で、フックが止められています" + effect);
        r.addAll(Sandbox.advice(List.of(managed, user), home.display(settings)));
        return r;
    }

    /** ファイルがないか読めなければ、何も書いていないものとして扱う。 */
    private static JsonNode parsed(Path file) throws IOException {
        try {
            return Files.isReadable(file) ? new JsonFile(file).root : MissingNode.getInstance();
        } catch (UnusableException e) {
            return MissingNode.getInstance();
        }
    }

    private List<String> registerCommand() {
        List<String> c = claude("mcp", "add", "--scope", "user", Program.NAME, "--");
        c.addAll(program.serveCommand());
        return c;
    }

    private static List<String> claude(String... args) {
        List<String> c = new ArrayList<>(Program.WINDOWS ? List.of("cmd", "/c", "claude") : List.of("claude"));
        c.addAll(Arrays.asList(args));
        return c;
    }

    private static boolean run(List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            if (p.waitFor(60, TimeUnit.SECONDS)) return p.exitValue() == 0;
            p.destroyForcibly();
            return false;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
