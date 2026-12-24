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
import java.util.function.Function;

/** db-mcp connection … 引数で渡されなかった値だけを尋ね、最後の確認は必ず人に求める。 */
final class Connections {
    private static final String FREELY = "データの変更は確認なし、危険な変更と表定義の変更は毎回確認";
    private static final String CAREFULLY = "データの変更も確認（会話の間だけ許すこともできる）、危険な変更と表定義の変更は毎回確認";

    /** 接続先を追加するときの権限。 */
    enum Template {
        READ_ONLY("read-only", "読み取りだけ", null), WRITE_FREELY("write-freely", "開発用。" + FREELY, Permission.ALLOW),
        WRITE_CAREFULLY("write-carefully", "慎重に書く。" + CAREFULLY, Permission.ASK);

        private final String key, label;
        private final Permission change;

        Template(String key, String label, Permission change) {
            this.key = key;
            this.label = label;
            this.change = change;
        }

        private Map<SqlKind, Permission> permissions() {
            Map<SqlKind, Permission> all = new EnumMap<>(Map.of(SqlKind.READ, Permission.ALLOW, SqlKind.CHANGE, Permission.DENY,
                    SqlKind.RISKY_CHANGE, Permission.DENY, SqlKind.SCHEMA, Permission.DENY));
            if (change != null) all.putAll(writing(change));
            return all;
        }

        @Override public String toString() { return key; }
    }

    /** 登録済みの接続先に足す、書き込みの権限。 */
    enum Writing {
        FREELY("write-freely", Connections.FREELY, Permission.ALLOW), CAREFULLY("write-carefully", Connections.CAREFULLY, Permission.ASK), KEEP("keep", "今のまま変えない", null);

        private final String key, label;
        private final Permission change;

        Writing(String key, String label, Permission change) {
            this.key = key;
            this.label = label;
            this.change = change;
        }

        private Map<SqlKind, Permission> permissions() { return change == null ? Map.of() : writing(change); }

        @Override public String toString() { return key; }
    }

    private static Map<SqlKind, Permission> writing(Permission change) {
        return Map.of(SqlKind.CHANGE, change, SqlKind.RISKY_CHANGE, Permission.ASK, SqlKind.SCHEMA, Permission.ASK);
    }

    /** 引数で渡されたアカウント。null の値は尋ねる。パスワードは引数では受け取らず、いつも端末で尋ねる。 */
    record Login(String user, SecretKind secret, List<String> command) {
        Login { user = stripped(user); }

        private boolean given() { return user != null || secret != null || command != null; }
    }

    /** 引数で渡された、新しい接続先の値。null の値は尋ねる。 */
    record New(String name, Environment environment, String driver, String url, String file, Login read, Boolean allowUnverified, Template permissions, Login write) {
        New {
            url = stripped(url);
            file = stripped(file);
        }
    }

    /** 尋ねたときの答えと同じように、前後の空白を除く。 */
    private static String stripped(String given) { return given == null ? null : given.strip(); }

    /** 確認の画面に出す文字列。改行や端末の制御文字、向きを変える文字で、見た目をごまかせないようにする。 */
    static String visible(String s) {
        StringBuilder b = new StringBuilder();
        s.codePoints().forEach(c -> {
            switch (Character.getType(c)) {
                case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> b.append(String.format("\\u%04x", c));
                default -> b.appendCodePoint(c);
            }
        });
        return b.toString();
    }

    /** 入力されたパスワード。使い終わったら中身を消す。 */
    private static final class Passwords implements AutoCloseable {
        private final Map<Use, char[]> values = new EnumMap<>(Use.class);

        void put(Use use, char[] password) {
            char[] old = values.put(use, password);
            if (old != null) Arrays.fill(old, '\0');
        }

        @Override public void close() { values.values().forEach(p -> Arrays.fill(p, '\0')); }
    }

    private static final Account NO_ACCOUNT = new Account("", SecretKind.NONE, List.of(), false);
    private static final Login NOTHING_GIVEN = new Login(null, null, null);
    private static final String NO_WRITE_ACCOUNT = "権限が読み取りだけなので、書き込み用のアカウントは登録できません";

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

    void add(New given) throws IOException, DbmcpException {
        t.print("接続先を追加します。途中でやめるときは Ctrl+C を押してください。");
        String name = value("<名前>", given.name, "名前（AIにはこの名前だけが見えます。例: dev-orders）", x -> !ConnectionConfig.NAME.matcher(x).matches()
                ? "使えるのは英数字と - と _ です（63文字まで）" : Files.exists(home.connectionConfig(x)) ? "この名前は登録済みです" : null);
        Environment environment = given.environment != null ? given.environment
                : Environment.values()[t.choose("環境", Arrays.stream(Environment.values()).map(e -> e.label).toList(), -1)];
        // 本番への書き込みは、コマンドでは用意しない。
        if (environment == Environment.PRODUCTION && given.permissions != null && given.permissions != Template.READ_ONLY)
            throw new Stop("環境が本番なので、--permissions には read-only だけを使えます");
        String driverName = driverName(given.driver);
        boolean sqlite = profile(driverName).equals("sqlite");
        // ドライバをダウンロードする前に、引数の間違いを知らせる。
        if (sqlite && (given.url != null || given.read.given() || given.write.given() || given.allowUnverified != null))
            throw new Stop("SQLiteにはアカウントがないので、接続先は --file だけで指定してください");
        if (!sqlite && given.file != null) throw new Stop("--file はSQLite用です。" + driverName + " の接続先は --url で指定してください");
        if (given.url != null) usable("--url", given.url, Connections::urlProblem);
        if (given.file != null) usable("--file", given.file, Connections::sqliteProblem);
        checkSecret(Use.READ, given.read);
        checkSecret(Use.WRITE, given.write);
        if ((environment == Environment.PRODUCTION || given.permissions == Template.READ_ONLY) && given.write.given()) throw new Stop(NO_WRITE_ACCOUNT);
        DriverConfig driver = driver(driverName);
        String url = sqlite ? "jdbc:sqlite:" + sqliteFile(value("--file", given.file, "DBのファイルの場所", Connections::sqliteProblem)) : url(driver, given.url);
        Account read = sqlite ? NO_ACCOUNT : readAccount(given);
        Template template = environment == Environment.PRODUCTION ? Template.READ_ONLY : given.permissions != null ? given.permissions
                : Template.values()[t.choose("権限のひな型（後から変えられます）", Arrays.stream(Template.values()).map(x -> x.label).toList(), 0)];
        if (template == Template.READ_ONLY && given.write.given()) throw new Stop(NO_WRITE_ACCOUNT);
        Account write = template == Template.READ_ONLY ? null : writeAccount(sqlite, given.write);
        ConnectionConfig c = ConnectionConfig.create(name, environment, driver.name(), url, read, write, template.permissions());

        summary(c).forEach(t::print);
        if (!t.confirm("この接続先を登録しますか", false)) throw new Stop("やめました。接続先は登録していません");
        try (Passwords passwords = new Passwords()) {
            for (Use use : Use.values()) password(c, use, passwords);
            SecureFiles.write(home.connectionConfig(name), c.toToml());
            save(store.connection(name), passwords);
            t.print("");
            t.print("登録しました: " + home.display(home.connectionConfig(name)));
            Doctor.Account result = given.allowUnverified != null ? new Doctor(store, workerJar, t::print).check(name) : verify(c, passwords);
            t.print("");
            t.print(result == Doctor.Account.FAILED ? "登録は残してあります。直した後に db-mcp doctor " + name + " で確かめてください"
                    : "使えるようになりました。アプリの再起動は要りません");
        }
    }

    /** 引数で渡されていれば、尋ねずに使う。使えない値なら、尋ね直さずに終える。 */
    private String value(String option, String given, String question, Function<String, String> problem) {
        return given == null ? t.ask(question, null, problem) : usable(option, given, problem);
    }

    private static String usable(String option, String given, Function<String, String> problem) {
        String p = problem.apply(given);
        if (p != null) throw new Stop(option + ": " + p);
        return given;
    }

    private static List<String> summary(ConnectionConfig c) {
        List<String> r = new ArrayList<>(List.of("", "登録する内容:", "  名前: " + c.name() + "（" + c.environment().label + "）", "  ドライバ: " + c.driver(), "  接続先: " + visible(c.url())));
        for (Use use : Use.values()) {
            Account a = c.account(use);
            if (a == null || a == NO_ACCOUNT) continue;
            r.add("  " + use.label + "のアカウント: " + (a.user().isEmpty() ? "ユーザー名なし" : visible(a.user())) + "、" + switch (a.secret()) {
                case VAULT -> "パスワードはこの後で入力";
                case COMMAND -> "パスワードはコマンドから取り出す: " + visible(String.join(" ", a.command()));
                case NONE -> "パスワードなし";
            });
        }
        r.add("  権限: " + permissions(c));
        if (c.read().allowUnverified()) r.add("  書き込めるかもしれないアカウントでも、確認なしで読みます");
        return r;
    }

    private static String permissions(ConnectionConfig c) {
        List<String> p = new ArrayList<>();
        c.permissions().forEach((k, v) -> p.add(k.label + "=" + v.key()));
        return String.join(" ", p);
    }

    private String url(DriverConfig driver, String given) {
        String example = Catalog.ALL.stream().filter(c -> c.driverClass().equals(driver.driverClass())).map(Catalog::urlExample).findFirst().orElse("jdbc:…");
        return value("--url", given, "接続URL（例: " + example + "）", Connections::urlProblem);
    }

    private static String urlProblem(String x) {
        if (!x.startsWith("jdbc:")) return "jdbc: で始めてください";
        if (x.matches("(?i)jdbc:h2:.*\\.mv\\.db(;.*)?")) return "H2のURLでは、最後の .mv.db を外してください";
        List<String> p = ConnectionConfig.urlProblems(x);
        return p.isEmpty() ? null : p.getFirst().replaceFirst("。.*", "") + "。URLからは外し、アカウントとして登録してください";
    }

    private Account readAccount(New given) {
        if (!given.read.given()) t.print("読み取り用のアカウントを登録します。SELECTだけを許したアカウントなら、確認なしで読めます。");
        Account a = account(Use.READ, given.read);
        return new Account(a.user(), a.secret(), a.command(), Boolean.TRUE.equals(given.allowUnverified));
    }

    /** つないで確かめる。読み取り用アカウントで書き込めないかが分からなければ、確かめ方と扱い方を尋ねる。 */
    private Doctor.Account verify(ConnectionConfig c, Passwords passwords) throws IOException, DbmcpException {
        Doctor doctor = new Doctor(store, workerJar, t::print);
        Doctor.Account result = doctor.check(c.name());
        if (result == Doctor.Account.UNKNOWN && c.environment() != Environment.PRODUCTION
                && t.confirm(c.write() != null ? "読み取り用アカウントで書き込めないことを、使い捨ての表で試しますか"
                        : "使い捨ての表で書き込めないことを試すために、表を作れるアカウントも登録しますか", false)) {
            if (c.write() == null) {
                ConnectionConfig both = c.withWrite(account(Use.WRITE, NOTHING_GIVEN), c.permissions());
                password(both, Use.WRITE, passwords);
                SecureFiles.write(home.connectionConfig(c.name()), both.toToml());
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

    /** 登録済みか、ダウンロードできるドライバの名前。 */
    private String driverName(String given) {
        if (given == null) return chooseDriver();
        if (installed(given) == null && Catalog.byName(given) == null)
            throw new Stop("--driver: " + given + " は登録されていません。先に db-mcp driver add <jar> で登録してください");
        return given;
    }

    private DriverConfig installed(String name) {
        DriverConfig d = store.drivers().get(name);
        return d != null && d.installed(home) ? d : null;
    }

    private String profile(String name) {
        DriverConfig d = installed(name);
        return d != null ? d.profile() : Catalog.byName(name).profile();
    }

    /** ダウンロードできるドライバがまだなければ、ここで登録する。 */
    private DriverConfig driver(String name) throws IOException {
        DriverConfig d = installed(name);
        if (d != null) return d;
        new Drivers(store, t).install(name, null);
        return store.drivers().get(name);
    }

    private String chooseDriver() {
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
        return names.get(t.choose("ドライバ", labels, -1));
    }

    private static void checkSecret(Use use, Login given) {
        if (given.command == null) return;
        if (given.secret != null && given.secret != SecretKind.COMMAND)
            throw new Stop(use.label + "のパスワードをコマンドから取り出すときは、保管の方法に command を指定するか、省いてください");
        if (given.command.getFirst().isBlank()) throw new Stop(use.label + "のパスワードを取り出すコマンドが空です");
    }

    private Account account(Use use, Login given) {
        String label = use.label;
        checkSecret(use, given);
        String user = given.user != null ? given.user : t.ask(label + "のユーザー名（なければそのままEnter）", "", x -> null);
        SecretKind kind = given.command != null ? SecretKind.COMMAND : given.secret != null ? given.secret
                : SecretKind.values()[t.choose(label + "のパスワード", List.of("端末で入力し、暗号化して保管する", "ほかのコマンドから取り出す（1Passwordなど）", "パスワードなし"), 0)];
        return new Account(user, kind, kind != SecretKind.COMMAND ? List.of() : given.command != null ? given.command : askCommand(), false);
    }

    private List<String> askCommand() {
        List<String> command = new ArrayList<>();
        t.print("コマンドと引数を1つずつ入力してください。空のまま Enter を押すと終わりです。");
        while (true) {
            String part = t.ask(command.isEmpty() ? "コマンド" : "引数" + command.size(), command.isEmpty() ? null : "", x -> null);
            if (part.isEmpty()) return List.copyOf(command);
            command.add(part);
        }
    }

    private Account writeAccount(boolean sqlite, Login given) {
        if (sqlite) return NO_ACCOUNT;
        if (!given.given()) t.print("書き込み用のアカウントを登録します。変えてよい表だけに権限を絞ったアカウントをすすめます。");
        return account(Use.WRITE, given);
    }

    /** 登録済みの接続先に、書き込み用のアカウントを足す。人が書いたコメントや上限を残すため、ファイルの一部だけを直す。 */
    void write(String name, Login given, Writing chosen) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        Key key = key();
        new Approvals(home).check(key, e);
        ConnectionConfig c = e.config();
        Path file = home.connectionConfig(name);
        if (c.environment() == Environment.PRODUCTION)
            throw new Stop("環境が本番なので、このコマンドでは書き込みを用意しません。\nそれでも書き込むなら、" + home.display(file)
                    + " に [write] を足し、[permissions] を直してから、db-mcp connection review " + name + " を実行してください");
        try (Passwords passwords = new Passwords()) {
            Account write = c.write();
            boolean sqlite = e.driver().profile().equals("sqlite");
            if (sqlite && given.given()) throw new Stop("SQLiteにはアカウントがないので、--permissions だけを指定してください");
            if (write != null && given.given())
                throw new Stop("書き込み用のアカウントは登録済みです。変えるときは、" + home.display(file) + " の [write] を直してから、db-mcp connection review " + name + " を実行してください");
            boolean added = write == null;
            if (added) write = writeAccount(sqlite, given);
            else t.print("書き込み用のアカウントは登録済みです。権限だけを直します。");
            Writing writing = chosen != null ? chosen : Writing.values()[t.choose("書き込みの権限", Arrays.stream(Writing.values()).map(x -> x.label).toList(), 0)];
            Map<SqlKind, Permission> permissions = new EnumMap<>(c.permissions());
            permissions.putAll(writing.permissions());
            ConnectionConfig wanted = c.withWrite(write, permissions);
            if (added) password(wanted, Use.WRITE, passwords);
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
                    throw new Stop("設定ファイルの書き方が変わっているので、自動では直せませんでした。何も変えていません。\n" + home.display(file) + " を手で直し、db-mcp connection review " + name + " を実行してください");
                List<String> changes = new Approvals(home).differences(key, now);
                if (!changes.isEmpty()) {
                    t.print("変わるところ:");
                    changes.forEach(x -> t.print("  " + visible(x)));
                    if (!t.confirm("この設定にしますか", false)) throw new Stop("やめました。何も変えていません");
                }
                if (!Approvals.fingerprint(store.connection(name)).equals(Approvals.fingerprint(now))) throw new Stop("確認の間に設定が変わりました。もう一度実行してください");
                save(now, passwords);
                kept = true;
            } finally {
                if (!kept) SecureFiles.write(file, before);
            }
        }
        t.print("登録しました。アプリの再起動は要りません");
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
            String state = "";
            try {
                store.connection(e.name());
                approvals.check(Key.load(store.settings().keyFile()), e);
            } catch (DbmcpException x) {
                state = "  使えません: " + x.getMessage() + (x.command == null ? "" : " → " + x.command);
            }
            out.accept(e.name() + "  " + e.config().environment().label + "  " + e.config().driver() + "  " + permissions(e.config()) + state);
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
        try (Passwords p = new Passwords()) {
            password(e.config(), use, p);
            new Vault(home).put(key(), e.config(), use, p.values.get(use));
        }
        t.print("保管しました");
    }

    /** 保管するパスワードがあれば尋ねる。送り先を見てから入力できるようにする。 */
    private void password(ConnectionConfig c, Use use, Passwords passwords) {
        Account a = c.account(use);
        if (a == null || a.secret() != SecretKind.VAULT) return;
        t.print("送り先: " + visible(c.url()));
        passwords.put(use, t.password(use.label + (a.user().isEmpty() ? "" : "（" + visible(a.user()) + "）") + "のパスワード（画面には出ません）: "));
    }

    void review(String name) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        Key key = key();
        Approvals approvals = new Approvals(home);
        List<String> changes = approvals.differences(key, e);
        if (changes.isEmpty()) {
            t.print("設定は承認済みの内容と同じです");
        } else {
            t.print("承認した内容からの違い:");
            changes.forEach(x -> t.print("  " + visible(x)));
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
