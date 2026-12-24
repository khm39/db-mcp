package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.Approvals.WriteTest;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.Environment;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.sql.SqlKind;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.core.secret.Key;
import com.kuraft.dbmcp.core.secret.Secrets;
import com.kuraft.dbmcp.core.service.Service;
import com.kuraft.dbmcp.core.worker.WorkerPool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** db-mcp doctor … */
final class Doctor {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final ConfigStore store;
    private final Home home;
    private final Path workerJar;
    private final Consumer<String> out;

    Doctor(ConfigStore store, Path workerJar, Consumer<String> out) {
        this.store = store;
        this.home = store.home();
        this.workerJar = workerJar;
        this.out = out;
    }

    /** UNKNOWN は、権限の一覧からは分からず、--write-test でも試していないもの。 */
    enum Account { READ_ONLY, UNVERIFIED, UNKNOWN, FAILED }

    /** 表は作らず、書き込みもしない。 */
    Account check(String name) {
        store.settings().problems().forEach(p -> out.accept("✗ settings.toml: " + p));
        try {
            Entry e = store.connection(name);
            out.accept("✓ 設定ファイルを読めました（" + e.config().environment().label + "、ドライバ " + e.config().driver() + "）");
            Key key = Key.load(store.settings().keyFile());
            if (!SecureFiles.isPrivate(home.root())) out.accept("! " + home.display(home.root()) + " を、本人以外も読める状態です。権限を本人だけにしてください");
            new Approvals(home).check(key, e);
            out.accept("✓ 設定は承認済みです");
            try (WorkerPool pool = pool()) {
                Map<String, Object> r = pool.use(e, Use.READ, w -> w.call(Map.of("type", "check"), LIMIT));
                out.accept("✓ 接続できました: " + r.get("product") + " " + first(r.get("productVersion")) + " / " + r.get("driver") + " " + first(r.get("driverVersion")));
                out.accept("verified".equals(r.get("readOnlyTransaction")) ? "✓ 読み取り専用のトランザクションになることを確かめました"
                        : "- この製品では、読み取り専用のトランザクションになったかを確かめられません");
                Object readOnly = r.get("accountReadOnly");
                List<?> findings = r.get("findings") instanceof List<?> f ? f : List.of();
                WriteTest t = new Approvals(home).writeTest(key, e);
                if (!writing(pool, e, t)) return Account.FAILED;
                if (Boolean.TRUE.equals(readOnly)) {
                    out.accept(findings.isEmpty() ? "✓ 読み取り用アカウントには、書き込む権限がありません" : "✓ 書き込めないことを確かめました。" + findings.getFirst());
                    return Account.READ_ONLY;
                }
                if (readOnly == null && t != null && t.readRefused()) {
                    out.accept("✓ 読み取り用アカウントで書き込めないことを、--write-test で確かめてあります");
                    return Account.READ_ONLY;
                }
                out.accept("! 読み取り用アカウントで書き込めないことを、確かめられませんでした");
                findings.forEach(x -> out.accept("    " + x.toString().replace("<名前>", name)));
                out.accept(e.config().read().allowUnverified() ? "  allow_unverified = true なので、確認なしで読みます"
                        : "  このままでも使えますが、読み取りのたびに確認のフォームが出ます");
                return readOnly == null && t == null ? Account.UNKNOWN : Account.UNVERIFIED;
            }
        } catch (DbmcpException x) {
            out.accept("✗ " + Service.describe(x).replaceFirst("\n.*", ""));
            if (x.command != null) out.accept("  次のコマンドで直せます: " + x.command);
            return Account.FAILED;
        } catch (IOException x) {
            out.accept("✗ " + x.getMessage());
            return Account.FAILED;
        }
    }

    /** 書き込み用アカウントでつないでみる。つなげなければ false。 */
    private boolean writing(WorkerPool pool, Entry e, WriteTest t) {
        boolean allowed = e.config().permissions().entrySet().stream().anyMatch(p -> p.getKey() != SqlKind.READ && p.getValue() != Permission.DENY);
        if (e.config().write() == null) {
            if (allowed) out.accept("! 書き込みを許していますが、書き込み用のアカウントがないので書き込めません。db-mcp connection write " + e.name() + " で登録できます");
            return true;
        }
        try {
            Map<String, Object> r = pool.use(e, Use.WRITE, w -> w.call(Map.of("type", "checkWrite"), LIMIT));
            out.accept("✓ 書き込み用アカウントで接続できました" + (allowed ? "" : "。ただし、権限の設定で書き込みを禁止しています"));
            Map<?, ?> can = (Map<?, ?>) r.get("reversible");
            Object data = can.get("data") == null ? t == null ? null : (Object) t.rollbackWorks() : can.get("data");
            out.accept(Boolean.TRUE.equals(data) ? "✓ データの変更は、件数が合わなければ取り消せます"
                    : data == null ? "- データの変更を取り消せるかは、分かりません。db-mcp doctor " + e.name() + " --write-test で確かめられます（開発と検証だけ）。それまでは、危険な変更として扱います"
                    : "! データの変更を取り消せないので、危険な変更として扱います");
            if (!Boolean.TRUE.equals(can.get("schema"))) out.accept("- 表定義の変更は、この製品では取り消せません");
            if (r.get("findings") instanceof List<?> f) f.forEach(x -> out.accept("! 書き込み用アカウント: " + x));
            if (e.config().environment() == Environment.PRODUCTION) out.accept("! 本番の接続先に、書き込み用アカウントがあります。このアカウントがDB MCPを通さずに使われることは、完全には防げません");
            return true;
        } catch (DbmcpException x) {
            out.accept("✗ 書き込み用アカウント: " + Service.describe(x).replaceFirst("\n.*", ""));
            if (x.command != null) out.accept("  次のコマンドで直せます: " + x.command);
            return false;
        }
    }

    private static String first(Object text) { return String.valueOf(text).lines().findFirst().orElse(""); }

    private WorkerPool pool() { return new WorkerPool(home, workerJar, new Secrets(store), LIMIT); }

    /** 使い捨ての表を作り、書き込みの拒否、取り消し、準備だけの検査を試す。 */
    boolean writeTest(String name, Terminal t) throws DbmcpException, IOException {
        Entry e = store.connection(name);
        Key key = Key.load(store.settings().keyFile());
        Approvals approvals = new Approvals(home);
        approvals.check(key, e);
        if (e.config().environment() == Environment.PRODUCTION) throw new Stop("環境が本番なので、--write-test は実行しません");
        if (e.config().write() == null)
            throw new Stop("--write-test には、表を作れるアカウントが要ります。\n" + home.display(home.connectionConfig(name)) + " に [write] を足して db-mcp connection approve " + name + " を実行するか、db-mcp connection write " + name + " で登録してください");
        byte[] random = new byte[4];
        new SecureRandom().nextBytes(random);
        String table = "db_mcp_test_" + java.util.HexFormat.of().formatHex(random);
        if (!t.confirm("接続先 " + name + "（" + e.config().environment().label + "）に、使い捨ての表 " + table + " を作り、試した後に消します。よいですか", false)) throw new Stop("やめました");

        try (WorkerPool pool = pool()) {
            step(pool, e, Use.WRITE, "create", table);
            boolean readRefused, rollback, prepare;
            try {
                Map<String, Object> refused = step(pool, e, Use.READ, "refused", table);
                Object writable = step(pool, e, Use.READ, "privileges", table).get("writable");
                List<String> passed = List.of("insert", "update", "delete", "create").stream().filter(k -> refused.get(k) == null).toList();
                boolean others = writable instanceof List<?> l && !l.isEmpty();
                readRefused = passed.isEmpty() && !others;
                out.accept(readRefused ? "✓ 読み取り用アカウントでの書き込みは、すべて拒否されました"
                        : !passed.isEmpty() ? "! 読み取り用アカウントで書き込めてしまいました: " + String.join("、", passed) : "! 読み取り用アカウントに、書き込める表があります: " + writable);
                if (readRefused && writable == null) out.accept("  この製品では、ほかの表の権限までは調べられませんでした");
                rollback = Integer.valueOf(1).equals(step(pool, e, Use.WRITE, "rollback", table).get("rows"));
                // 読み取り用アカウントが書けていれば件数が変わるので、作り直さずに前の件数と比べられない。
                out.accept(rollback ? "✓ 書き込みを取り消せました" : passed.isEmpty() ? "! 書き込みを取り消しても残りました" : "- 取り消しは確かめられませんでした");
                Map<String, Object> p = step(pool, e, Use.WRITE, "prepare", table);
                prepare = rollback && Integer.valueOf(1).equals(p.get("rows")) && p.get("badColumn") != null;
                out.accept(prepare ? "✓ 準備だけでは実行されず、列名の間違いも見つかりました" : "- 実行前の検査は、この接続先では使いません");
            } finally {
                try {
                    step(pool, e, Use.WRITE, "drop", table);
                    out.accept("✓ 使い捨ての表を消しました");
                } catch (DbmcpException x) {
                    out.accept("✗ 使い捨ての表 " + table + " を消せませんでした。手で消してください: " + x.getMessage());
                }
            }
            approvals.saveWriteTest(key, e, new WriteTest(readRefused, rollback, prepare));
            return readRefused;
        }
    }

    private static Map<String, Object> step(WorkerPool pool, Entry e, Use use, String step, String table) throws DbmcpException {
        return pool.use(e, use, w -> w.call(Map.of("type", "writeTest", "step", step, "table", table), LIMIT));
    }
}
