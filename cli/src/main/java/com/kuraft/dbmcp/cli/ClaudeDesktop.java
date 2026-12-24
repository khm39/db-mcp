package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import com.kuraft.dbmcp.core.config.Home;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.node.ObjectNode;

/** Claude Desktop。設定ファイルに登録だけを書く。権限のルールやフックはない。 */
final class ClaudeDesktop implements App {
    private static final String FILE = "claude_desktop_config.json", SERVERS = "mcpServers";

    private final Home home;
    private final Program program;
    /** 登録を書くファイル。Windowsでは複数になることがある。 */
    private final List<Path> files;

    ClaudeDesktop(Home home, Program program, List<Path> files) {
        this.home = home;
        this.program = program;
        this.files = files;
    }

    /**
     * 設定ファイルの場所。Windowsでは、入れ方と版によって読む場所が違うという報告があるので、あるものすべてに書く。
     * 読まれないファイルに書いても、害はない。
     */
    static List<Path> files(String os, Map<String, String> env, Path userHome) throws IOException {
        if (os.startsWith("Mac")) return List.of(userHome.resolve("Library/Application Support/Claude").resolve(FILE));
        if (!os.startsWith("Windows")) return List.of(directory(env, "XDG_CONFIG_HOME", userHome.resolve(".config")).resolve("Claude").resolve(FILE));
        Path documented = directory(env, "APPDATA", userHome.resolve("AppData/Roaming")).resolve("Claude");
        Path local = directory(env, "LOCALAPPDATA", userHome.resolve("AppData/Local"));
        List<Path> found = new ArrayList<>();
        if (Files.isDirectory(documented)) found.add(documented.resolve(FILE));
        for (Path p : packages(local.resolve("Packages")))
            if (Files.isDirectory(p.resolve("LocalCache/Roaming/Claude"))) found.add(p.resolve("LocalCache/Roaming/Claude").resolve(FILE));
        for (Path p : packages(local.resolve("Claude-Data"))) found.add(p.resolve(FILE));
        return found.isEmpty() ? List.of(documented.resolve(FILE)) : found;
    }

    private static Path directory(Map<String, String> env, String name, Path fallback) {
        String s = env.get(name);
        return s == null || s.isBlank() ? fallback : Path.of(s);
    }

    /** ストア形式で入れたときのフォルダ。 */
    private static List<Path> packages(Path parent) throws IOException {
        List<Path> r = new ArrayList<>();
        if (!Files.isDirectory(parent)) return r;
        try (DirectoryStream<Path> all = Files.newDirectoryStream(parent, "[Cc]laude_*")) {
            all.forEach(r::add);
        }
        return r;
    }

    @Override public String label() { return "Claude Desktop"; }

    @Override public boolean present() { return files.stream().anyMatch(f -> Files.isDirectory(f.getParent())); }

    /** 1つでも足りなければ、足りないとする。 */
    @Override public Registration registration() throws IOException, UnusableException {
        Registration all = Registration.OK;
        for (Path f : files) {
            Registration r = program.registration(new JsonFile(f).root);
            if (r == Registration.OTHER) return r;
            if (r == Registration.MISSING) all = r;
        }
        return all;
    }

    @Override public Plan install() throws IOException, UnusableException {
        return plan(Registration.MISSING, "に登録を足す", root -> JsonFile.object(root, SERVERS).set(Program.NAME, program.entry()));
    }

    @Override public Plan remove() throws IOException, UnusableException {
        return plan(Registration.OK, "から登録を外す", root -> JsonFile.object(root, SERVERS).remove(Program.NAME));
    }

    private interface Edit { void apply(ObjectNode root) throws UnusableException; }

    /** 登録が state になっているファイルだけを直す。 */
    private Plan plan(Registration state, String what, Edit edit) throws IOException, UnusableException {
        List<String> steps = new ArrayList<>();
        List<JsonFile> changed = new ArrayList<>();
        for (Path path : files) {
            JsonFile f = new JsonFile(path);
            if (program.registration(f.root) != state || contains(changed, path)) continue;
            try {
                edit.apply(f.root);
            } catch (UnusableException e) {
                throw e.in(path);
            }
            steps.add(home.display(path) + " " + what + "（控えを同じフォルダに取ります）");
            changed.add(f);
        }
        // 開いている間は、アプリが覚えている古い設定で書き戻すことがある。
        if (!steps.isEmpty()) steps.add("! Claude Desktopが開いていれば、先に終了してください。開いたままだと、書いた設定が消えることがあります");
        return new Plan(steps, out -> {
            for (JsonFile f : changed) f.save(out);
        });
    }

    /** リンクなどで、別の場所に見えても同じファイルなら、1回だけ書く。2回目には、自分の書き込みを、ほかのプログラムのものと取り違える。 */
    private static boolean contains(List<JsonFile> changed, Path path) throws IOException {
        for (JsonFile f : changed) {
            // まだないファイルは、フォルダが同じなら、書く先も同じになる。
            boolean written = Files.exists(f.path) && Files.exists(path);
            Path a = written ? f.path : f.path.getParent(), b = written ? path : path.getParent();
            if (Files.exists(a) && Files.exists(b) && (written || f.path.getFileName().equals(path.getFileName())) && Files.isSameFile(a, b)) return true;
        }
        return false;
    }

    @Override public List<String> advice() {
        return List.of("- Claude Desktopのチャットでは、確認のフォームが出ないことがあります。そのときは、確認が要る操作を実行しません");
    }
}
