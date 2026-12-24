package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Account;
import com.kuraft.dbmcp.core.config.ConnectionConfig.SecretKind;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.DriverConfig;
import com.kuraft.dbmcp.core.config.Environment;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.core.secret.Key;
import com.kuraft.dbmcp.core.secret.Vault;
import com.kuraft.dbmcp.core.sql.SqlKind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** db-mcp connection … */
final class Connections {
    /** 入力されたパスワード。使い終わったら中身を消す。 */
    private static final class Passwords implements AutoCloseable {
        private final Map<Use, char[]> values = new EnumMap<>(Use.class);

        void put(Use use, char[] password) {
            char[] old = values.put(use, password);
            if (old != null) Arrays.fill(old, '\0');
        }

        @Override public void close() { values.values().forEach(p -> Arrays.fill(p, '\0')); }
    }

    private final ConfigStore store;
    private final Home home;
    private final Terminal t;
    private final Path workerJar;

    Connections(ConfigStore store, Path workerJar, Terminal t) {
        this.store = store;
        this.home = store.home();
        this.workerJar = workerJar;
        this.t = t;
    }

    void add() throws IOException, DbmcpException {
        t.print("接続先を追加します。途中でやめるときは Ctrl+C を押してください。");
        String name = t.ask("名前（AIにはこの名前だけが見えます。例: dev-orders）", null, x -> !ConnectionConfig.NAME.matcher(x).matches()
                ? "使えるのは英数字と - と _ です（63文字まで）" : Files.exists(home.connectionConfig(x)) ? "この名前は登録済みです" : null);
        Environment environment = Environment.values()[t.choose("環境", Arrays.stream(Environment.values()).map(e -> e.label).toList(), -1)];
        DriverConfig driver = chooseDriver();
        try (Passwords passwords = new Passwords()) {
            Address address = address(driver, passwords);
            Map<SqlKind, Permission> permissions = permissions(environment);
            Account write = permissions.get(SqlKind.CHANGE) == Permission.DENY ? null : writeAccount(driver, passwords);
            ConnectionConfig c = ConnectionConfig.create(name, environment, driver.name(), address.url, address.read, write, permissions);
            SecureFiles.write(home.connectionConfig(name), c.toToml());
            save(store.connection(name), passwords);
            t.print("");
            t.print("登録しました: " + home.display(home.connectionConfig(name)));
            Doctor.Account result = verify(c, passwords);
            t.print("");
            t.print(result == Doctor.Account.FAILED ? "登録は残してあります。直した後に db-mcp doctor " + name + " で確かめてください"
                    : "使えるようになりました。Claude Codeの再起動は要りません");
        }
    }

    private record Address(String url, Account read) {}

    private Address address(DriverConfig driver, Passwords passwords) {
        if (driver.profile().equals("sqlite"))
            return new Address("jdbc:sqlite:" + sqliteFile(t.ask("DBのファイルの場所", null, Connections::sqliteProblem)), new Account("", SecretKind.NONE, List.of(), false));
        String example = Catalog.ALL.stream().filter(c -> c.driverClass().equals(driver.driverClass())).map(Catalog::urlExample).findFirst().orElse("jdbc:…");
        String url = t.ask("接続URL（例: " + example + "）", null, x -> {
            if (!x.startsWith("jdbc:")) return "jdbc: で始めてください";
            if (x.matches("(?i)jdbc:h2:.*\\.mv\\.db(;.*)?")) return "H2のURLでは、最後の .mv.db を外してください";
            List<String> p = ConnectionConfig.urlProblems(x);
            return p.isEmpty() ? null : p.getFirst().replaceFirst("。.*", "") + "。この後で別に尋ねるので、URLからは外してください";
        });
        t.print("読み取り用のアカウントを登録します。SELECTだけを許したアカウントなら、確認なしで読めます。");
        return new Address(url, account(Use.READ, passwords));
    }

    /** つないで確かめる。読み取り用アカウントで書き込めないかが分からなければ、確かめ方と扱い方を尋ねる。 */
    private Doctor.Account verify(ConnectionConfig c, Passwords passwords) throws IOException, DbmcpException {
        Doctor doctor = new Doctor(store, workerJar, t::print);
        Doctor.Account result = doctor.check(c.name());
        if (result == Doctor.Account.UNKNOWN && c.environment() != Environment.PRODUCTION
                && t.confirm(c.write() != null ? "読み取り用アカウントで書き込めないことを、使い捨ての表で試しますか"
                        : "使い捨ての表で書き込めないことを試すために、表を作れるアカウントも登録しますか", false)) {
            if (c.write() == null) {
                SecureFiles.write(home.connectionConfig(c.name()), c.withWrite(account(Use.WRITE, passwords), c.permissions()).toToml());
                save(store.connection(c.name()), passwords);
            }
            result = doctor.writeTest(c.name(), t) ? Doctor.Account.READ_ONLY : Doctor.Account.UNVERIFIED;
        }
        if (result == Doctor.Account.UNVERIFIED || result == Doctor.Account.UNKNOWN) offerUnverified(c.name());
        return result;
    }

    private static Path sqliteFile(String text) {
        String x = text.strip();
        if (x.startsWith("~/")) x = System.getProperty("user.home") + x.substring(1);
        return Path.of(x).toAbsolutePath().normalize();
    }

    /** 場所を間違えたまま登録しないように、本当にSQLiteのファイルかを見る。 */
    static String sqliteProblem(String text) {
        try {
            Path p = sqliteFile(text);
            if (p.toString().contains("?")) return "名前に ? のあるファイルは使えません";
            if (!Files.isRegularFile(p)) return "ファイルがありません: " + p;
            if (Files.size(p) == 0) return null; // 表が1つもないDB
            try (var in = Files.newInputStream(p)) {
                return new String(in.readNBytes(16), java.nio.charset.StandardCharsets.ISO_8859_1).equals("SQLite format 3\0") ? null
                        : "SQLiteのDBではないか、暗号化されたファイルです: " + p;
            }
        } catch (IOException | java.nio.file.InvalidPathException e) {
            return "読めません: " + e.getMessage();
        }
    }

    private DriverConfig chooseDriver() throws IOException {
        List<String> names = new ArrayList<>(), labels = new ArrayList<>();
        store.drivers().values().stream().filter(d -> d.installed(home)).forEach(d -> {
            names.add(d.name());
            labels.add(d.name() + "（登録済み）");
        });
        for (Catalog c : Catalog.ALL)
            if (!names.contains(c.name())) {
                names.add(c.name());
                labels.add(c.label() + "（ダウンロードする）");
            }
        t.print("ほかのDBを使うときは、先に db-mcp driver add <jar> でjarを登録してください。");
        String name = names.get(t.choose("ドライバ", labels, -1));
        DriverConfig d = store.drivers().get(name);
        if (d == null || !d.installed(home)) {
            new Drivers(store, t).install(name);
            d = store.drivers().get(name);
        }
        return d;
    }

    private Account account(Use use, Passwords passwords) {
        String label = use.label;
        String user = t.ask(label + "のユーザー名（なければそのままEnter）", "", x -> null);
        int kind = t.choose(label + "のパスワード", List.of("ここで入力し、暗号化して保管する", "ほかのコマンドから取り出す（1Passwordなど）", "パスワードなし"), 0);
        if (kind == 1) {
            List<String> command = new ArrayList<>();
            t.print("コマンドと引数を1つずつ入力してください。空のまま Enter を押すと終わりです。");
            while (true) {
                String part = t.ask(command.isEmpty() ? "コマンド" : "引数" + command.size(), command.isEmpty() ? null : "", x -> null);
                if (part.isEmpty()) break;
                command.add(part);
            }
            return new Account(user, SecretKind.COMMAND, List.copyOf(command), false);
        }
        if (kind == 2) return new Account(user, SecretKind.NONE, List.of(), false);
        passwords.put(use, t.password(label + "のパスワード（画面には出ません）: "));
        return new Account(user, SecretKind.VAULT, List.of(), false);
    }

    private Map<SqlKind, Permission> permissions(Environment environment) {
        Map<SqlKind, Permission> readOnly = new EnumMap<>(Map.of(SqlKind.READ, Permission.ALLOW, SqlKind.CHANGE, Permission.DENY,
                SqlKind.RISKY_CHANGE, Permission.DENY, SqlKind.SCHEMA, Permission.DENY));
        // 本番への書き込みは、コマンドでは用意しない。
        if (environment == Environment.PRODUCTION) return readOnly;
        int n = t.choose("権限のひな型（後から変えられます）", List.of("読み取りだけ", "開発用。" + FREELY, "慎重に書く。" + CAREFULLY), 0);
        if (n > 0) readOnly.putAll(writing(n == 1));
        return readOnly;
    }

    private static final String FREELY = "データの変更は確認なし、危険な変更と表定義の変更は毎回確認";
    private static final String CAREFULLY = "データの変更も確認（会話の間だけ許すこともできる）、危険な変更と表定義の変更は毎回確認";

    private static Map<SqlKind, Permission> writing(boolean freely) {
        return Map.of(SqlKind.CHANGE, freely ? Permission.ALLOW : Permission.ASK, SqlKind.RISKY_CHANGE, Permission.ASK, SqlKind.SCHEMA, Permission.ASK);
    }

    private Account writeAccount(DriverConfig driver, Passwords passwords) {
        if (driver.profile().equals("sqlite")) return new Account("", SecretKind.NONE, List.of(), false);
        t.print("書き込み用のアカウントを登録します。変えてよい表だけに権限を絞ったアカウントをすすめます。");
        return account(Use.WRITE, passwords);
    }

    /** 登録済みの接続先に、書き込み用のアカウントを足す。人が書いたコメントや上限を残すため、ファイルの一部だけを直す。 */
    void write(String name) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        Key key = key();
        new Approvals(home).check(key, e);
        ConnectionConfig c = e.config();
        Path file = home.connectionConfig(name);
        if (c.environment() == Environment.PRODUCTION)
            throw new Stop("環境が本番なので、このコマンドでは書き込みを用意しません。\nそれでも書き込むなら、" + home.display(file)
                    + " に [write] を足し、[permissions] を直してから、db-mcp connection approve " + name + " を実行してください");
        try (Passwords passwords = new Passwords()) {
            Account write = c.write();
            if (write == null) write = writeAccount(e.driver(), passwords);
            else t.print("書き込み用のアカウントは登録済みです。権限だけを直します。");
            int n = t.choose("書き込みの権限", List.of(FREELY, CAREFULLY, "今のまま変えない"), 0);
            Map<SqlKind, Permission> permissions = new EnumMap<>(c.permissions());
            if (n < 2) permissions.putAll(writing(n == 0));
            ConnectionConfig wanted = c.withWrite(write, permissions);
            String before = Files.readString(file);
            boolean kept = false;
            SecureFiles.write(file, withWrite(before, c, wanted));
            try {
                Entry now;
                try {
                    now = store.connection(name);
                } catch (DbmcpException x) {
                    now = null;
                }
                if (now == null || !now.config().canonical(e.driver()).equals(wanted.canonical(e.driver())))
                    throw new Stop("設定ファイルの書き方が変わっているので、自動では直せませんでした。何も変えていません。\n" + home.display(file) + " を手で直し、db-mcp connection approve " + name + " を実行してください");
                List<String> changes = new Approvals(home).differences(key, now);
                if (!changes.isEmpty()) {
                    t.print("変わるところ:");
                    changes.forEach(x -> t.print("  " + x));
                    if (!t.confirm("この設定にしますか", true)) throw new Stop("やめました。何も変えていません");
                }
                if (!Approvals.fingerprint(store.connection(name)).equals(Approvals.fingerprint(now))) throw new Stop("確認の間に設定が変わりました。もう一度実行してください");
                save(now, passwords);
                kept = true;
            } finally {
                if (!kept) SecureFiles.write(file, before);
            }
        }
        t.print("登録しました。Claude Codeの再起動は要りません");
        new Doctor(store, workerJar, t::print).check(name);
    }

    /** 直した結果が思った設定になったかは、呼ぶ側が読み直して確かめる。 */
    static String withWrite(String text, ConnectionConfig before, ConnectionConfig wanted) {
        List<String> lines = new ArrayList<>(text.lines().toList());
        int header = -1;
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).matches("\\s*\\[\\s*permissions\\s*].*")) header = i;
        if (header < 0) {
            lines.add("");
            lines.add("[permissions]                # allow / ask / deny");
            header = lines.size() - 1;
        }
        for (SqlKind k : SqlKind.values()) {
            String value = "\"" + wanted.permissions().get(k).key() + "\"";
            if (wanted.permissions().get(k) == before.permissions().get(k)) continue;
            boolean found = false;
            for (int i = header + 1; i < lines.size() && !lines.get(i).stripLeading().startsWith("["); i++) {
                if (!lines.get(i).matches("\\s*" + k.key + "\\s*=.*")) continue;
                lines.set(i, lines.get(i).replaceFirst("=\\s*(\"[^\"]*\"|'[^']*')", "= " + value));
                found = true;
            }
            if (!found) lines.add(header + 1, k.key + " = " + value);
        }
        if (before.write() == null) {
            lines.add("");
            lines.addAll(wanted.writeToml().lines().toList());
        }
        return String.join("\n", lines) + "\n";
    }

    private void offerUnverified(String name) throws IOException, DbmcpException {
        if (!t.confirm("書き込めるかもしれないアカウントのまま、確認なしで読めるようにしますか", false)) return;
        ConnectionConfig c = store.connection(name).config();
        Account r = new Account(c.read().user(), c.read().secret(), c.read().command(), true);
        SecureFiles.write(home.connectionConfig(name), c.withRead(r).toToml());
        new Approvals(home).approve(key(), store.connection(name));
        t.print("allow_unverified = true にしました");
    }

    private Key key() throws IOException, DbmcpException { return Key.loadOrCreate(store.settings().keyFile()); }

    private void save(Entry e, Passwords passwords) throws IOException, DbmcpException {
        Key key = key();
        Vault vault = new Vault(home);
        for (var p : passwords.values.entrySet()) vault.put(key, e.config(), p.getKey(), p.getValue());
        new Approvals(home).approve(key, e);
    }

    static void list(ConfigStore store, java.util.function.Consumer<String> out) {
        var all = store.connections().values();
        if (all.isEmpty()) out.accept("接続先はありません。db-mcp connection add で追加できます");
        Approvals approvals = new Approvals(store.home());
        for (Entry e : all) {
            if (!e.usable()) {
                out.accept(e.name() + "  使えません");
                e.problems().forEach(p -> out.accept("    " + p));
                continue;
            }
            List<String> p = new ArrayList<>();
            e.config().permissions().forEach((k, v) -> p.add(k.label + "=" + v.key()));
            String state = "";
            try {
                store.connection(e.name());
                approvals.check(Key.load(store.settings().keyFile()), e);
            } catch (DbmcpException x) {
                state = "  使えません: " + x.getMessage() + (x.command == null ? "" : " → " + x.command);
            }
            out.accept(e.name() + "  " + e.config().environment().label + "  " + e.config().driver() + "  " + String.join(" ", p) + state);
        }
    }

    void remove(String name) throws IOException {
        if (!ConnectionConfig.NAME.matcher(name).matches() || !Files.exists(home.connectionConfig(name))) throw new Stop("接続先がありません: " + name);
        if (!t.confirm("接続先 " + name + " の設定と、保管したパスワードを消します。よいですか", false)) throw new Stop("やめました。何も消していません");
        Files.delete(home.connectionConfig(name));
        new Vault(home).remove(name);
        new Approvals(home).remove(name);
        t.print("消しました: " + name);
    }

    void password(String name) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        boolean any = false;
        for (Use use : Use.values()) {
            if (e.config().account(use) == null || e.config().account(use).secret() != SecretKind.VAULT) continue;
            any = true;
            enter(e, use);
        }
        if (!any) throw new Stop("この接続先は、パスワードを保管しない設定です");
        new Doctor(store, workerJar, t::print).check(name);
    }

    private void enter(Entry e, Use use) throws IOException, DbmcpException {
        // 送り先を見てから入力できるようにする。
        t.print("送り先: " + e.config().url());
        char[] p = t.password(use.label + "（" + e.config().account(use).user() + "）のパスワード（画面には出ません）: ");
        try {
            new Vault(home).put(key(), e.config(), use, p);
        } finally {
            Arrays.fill(p, '\0');
        }
        t.print("保管しました");
    }

    void approve(String name) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        Key key = key();
        Approvals approvals = new Approvals(home);
        List<String> changes = approvals.differences(key, e);
        if (changes.isEmpty()) {
            t.print("設定は承認済みの内容と同じです");
        } else {
            t.print("承認した内容からの違い:");
            changes.forEach(x -> t.print("  " + x));
            if (!t.confirm("この設定を承認しますか", false)) throw new Stop("やめました。接続先 " + name + " は止まったままです");
            // 画面を見ている間に書き換えられたものを、承認しない。
            if (!Approvals.fingerprint(store.connection(name)).equals(Approvals.fingerprint(e))) throw new Stop("確認の間に設定が変わりました。もう一度実行してください");
            approvals.approve(key, e);
            t.print("承認しました");
        }
        for (Use use : Use.values()) {
            if (e.config().account(use) == null || e.config().account(use).secret() != SecretKind.VAULT) continue;
            try {
                new Vault(home).get(key, e.config(), use);
            } catch (DbmcpException x) {
                t.print(x.getMessage() + "。入れ直してください");
                enter(e, use);
            }
        }
    }
}
