package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.App.Plan;
import com.kuraft.dbmcp.cli.App.Registration;
import com.kuraft.dbmcp.cli.JsonFile.UnusableException;
import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.Home;
import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** db-mcp setup。プログラムを ~/.db-mcp に置き、選んだアプリに登録する。 */
final class Setup {
    /** 登録先。other は、設定を画面に出すだけで、どこにも書かない。 */
    enum Client {
        CLAUDE_CODE("claude-code"), CLAUDE_DESKTOP("claude-desktop"), OTHER("other");

        final String key;

        Client(String key) { this.key = key; }

        /** 引数で使う名前。 */
        @Override public String toString() { return key; }
    }

    private final Home home;
    private final Program program;
    /** 設定を直接書けるアプリ。 */
    private final Map<Client, App> apps = new EnumMap<>(Client.class);

    Setup(Home home, Map<String, String> env, Path userHome, Path runningJar) throws IOException {
        this.home = home;
        this.program = new Program(home, runningJar);
        apps.put(Client.CLAUDE_CODE, new ClaudeCode(home, program, env, userHome));
        apps.put(Client.CLAUDE_DESKTOP, new ClaudeDesktop(home, program, ClaudeDesktop.files(System.getProperty("os.name"), env, userHome)));
    }

    // ---- 確認 ----

    /** 足りないものがなければ true。何も書かない。clients が空なら、登録済みのアプリだけを調べる。 */
    boolean check(Set<Client> clients, Consumer<String> out) throws IOException {
        boolean ok = program.installed();
        out.accept(ok ? "✓ プログラムは " + home.display(home.root()) + " にあります" : "✗ プログラムが " + home.display(home.root()) + " に入っていません");
        boolean any = false;
        for (Map.Entry<Client, App> e : apps.entrySet()) {
            if (!clients.isEmpty() && !clients.contains(e.getKey())) continue;
            App app = e.getValue();
            try {
                Registration r = app.registration();
                // 登録だけがなく、ルールやほかのファイルの登録が残っていれば、途中で止まった設定として知らせる。
                if (r == Registration.MISSING && clients.isEmpty() && app.remove().empty()) {
                    out.accept("- " + app.label() + "には登録していません");
                    continue;
                }
                any = true;
                ok &= check(app, r, out);
            } catch (UnusableException x) {
                any = true;
                ok = false;
                out.accept("✗ " + app.label() + ": " + x.getMessage());
            }
        }
        if (clients.contains(Client.OTHER)) out.accept("- ほかのアプリの登録は、ここからは調べられません");
        return ok && (any || !clients.isEmpty());
    }

    private static boolean check(App app, Registration r, Consumer<String> out) throws IOException, UnusableException {
        if (r == Registration.OTHER) {
            out.accept("✗ " + app.label() + "に、" + Program.NAME + " という名前で別のサーバーが登録されています");
            return false;
        }
        Plan missing = app.install();
        out.accept(missing.empty() ? "✓ " + app.label() + "に登録されています" : "✗ " + app.label() + "の設定に足りないものがあります");
        missing.steps().forEach(s -> out.accept("    " + s));
        app.advice().forEach(out);
        return missing.empty();
    }

    // ---- 設定と取り消し ----

    /** 使うアプリを1つずつ尋ねる。 */
    Set<Client> choose(Terminal t) throws IOException {
        Set<Client> r = EnumSet.noneOf(Client.class);
        t.print("DB MCP を使うアプリを選んでください。");
        for (Map.Entry<Client, App> e : apps.entrySet())
            if (t.confirm("  " + e.getValue().label() + "に登録しますか", e.getValue().present())) r.add(e.getKey());
        if (t.confirm("  ほかのアプリに貼り付ける設定を表示しますか", r.isEmpty())) r.add(Client.OTHER);
        if (r.isEmpty()) throw new Stop("やめました。何も書いていません");
        return r;
    }

    /** 変えることを見せ、confirmed が true を返したら行う。選んだアプリに登録できていれば true。 */
    boolean install(Set<Client> clients, Confirmation confirmed, Consumer<String> out) throws IOException {
        Map<App, Plan> plans = new LinkedHashMap<>();
        for (Map.Entry<Client, App> e : apps.entrySet()) if (clients.contains(e.getKey())) plans.put(e.getValue(), plan(e.getValue(), Setup::installPlan));
        boolean copy = program.needsCopy();
        if (copy || plans.values().stream().anyMatch(p -> !p.empty())) {
            out.accept("次のことを行います。");
            if (copy) out.accept("  プログラムを " + home.display(home.root()) + " に置く（" + home.display(program.script()) + "）");
            print(plans, out);
            if (!confirmed.ask("行いますか", true)) throw new Stop("やめました。何も書いていません");
            home.create();
            if (copy) program.copy();
            for (Plan p : plans.values()) p.apply(out);
            out.accept("");
        } else if (!plans.isEmpty()) {
            out.accept("変えるものはありません。設定は済んでいます。");
        }
        boolean ok = plans.isEmpty() || check(EnumSet.copyOf(clients), out);
        if (ok && !plans.isEmpty())
            out.accept("終わりました。登録したアプリは、開き直すと使えます。\n次は " + home.display(program.script()) + " connection add で接続先を追加してください。");
        if (clients.contains(Client.OTHER)) OtherApps.settings(program).forEach(out);
        return ok;
    }

    interface Confirmation { boolean ask(String question, boolean fallback); }

    /** clients が空なら、登録したすべてのアプリから外す。 */
    void remove(Set<Client> clients, Terminal t) throws IOException {
        Map<App, Plan> plans = new LinkedHashMap<>();
        for (Map.Entry<Client, App> e : apps.entrySet()) {
            if (!clients.isEmpty() && !clients.contains(e.getKey())) continue;
            Plan p;
            try {
                p = plan(e.getValue(), App::remove);
            } catch (Stop x) {
                // 使っていないアプリの設定が壊れているだけで、ほかのアプリから外せなくなることを防ぐ。
                if (!clients.isEmpty()) throw x;
                throw new Stop(x.getMessage() + "\nほかのアプリからだけ外すときは、--remove に --client を付けて、"
                        + String.join("、", apps.keySet().stream().filter(c -> c != e.getKey()).map(Client::toString).toList()) + " のように指定してください");
            }
            if (!p.empty()) plans.put(e.getValue(), p);
        }
        if (plans.isEmpty()) {
            t.print("外すものはありません");
            return;
        }
        t.print("次のものを外します。接続先とパスワード（" + home.display(home.root()) + "）は残します。");
        print(plans, t::print);
        if (!t.confirm("行いますか", false)) throw new Stop("やめました。何も書いていません");
        for (Plan p : plans.values()) p.apply(t::print);
        t.print("外しました");
    }

    private static void print(Map<App, Plan> plans, Consumer<String> out) {
        plans.forEach((app, p) -> {
            if (p.empty()) return;
            out.accept("  " + app.label());
            p.steps().forEach(s -> out.accept("    " + s));
        });
    }

    private interface Planner { Plan of(App app) throws IOException, UnusableException; }

    /** 同じ名前の別のサーバーは、上書きしない。外すときは、それに触らずに残りを外せるので、止めない。 */
    private static Plan installPlan(App app) throws IOException, UnusableException {
        if (app.registration() == Registration.OTHER)
            throw new Stop(app.label() + "に、" + Program.NAME + " という名前で別のサーバーが登録されています。何も書いていません。\n先にそのサーバーの登録を外してください");
        return app.install();
    }

    /** 直せない設定が1つでもあれば、どのアプリにも書かないうちにやめる。 */
    private static Plan plan(App app, Planner planner) throws IOException {
        try {
            return planner.of(app);
        } catch (UnusableException e) {
            throw new Stop(app.label() + "の設定を直せないので、何も書いていません: " + e.getMessage());
        }
    }
}
