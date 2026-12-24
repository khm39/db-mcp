package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.core.config.Approvals;
import com.kuraft.dbmcp.core.config.ConfigStore.Entry;
import com.kuraft.dbmcp.core.config.ConnectionConfig;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Account;
import com.kuraft.dbmcp.core.config.ConnectionConfig.SecretKind;
import com.kuraft.dbmcp.core.config.ConnectionConfig.Use;
import com.kuraft.dbmcp.core.config.Environment;
import com.kuraft.dbmcp.core.config.Permission;
import com.kuraft.dbmcp.core.config.TestHome;
import com.kuraft.dbmcp.core.secret.Vault;
import com.kuraft.dbmcp.core.sql.SqlKind;
import com.kuraft.dbmcp.core.worker.TestDb;
import com.kuraft.dbmcp.wire.Frames;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** DB MCP を使う人のホームフォルダ。ビルドしたjarを、本物の端末と環境変数で動かす。 */
final class UserHome {
    /** 権限のひな型「開発用」と同じ。 */
    static final Map<SqlKind, Permission> FREELY = Map.of(SqlKind.READ, Permission.ALLOW, SqlKind.CHANGE, Permission.ALLOW,
            SqlKind.RISKY_CHANGE, Permission.ASK, SqlKind.SCHEMA, Permission.ASK);
    /** 権限のひな型「慎重に書く」と同じ。 */
    static final Map<SqlKind, Permission> CAREFULLY = Map.of(SqlKind.READ, Permission.ALLOW, SqlKind.CHANGE, Permission.ASK,
            SqlKind.RISKY_CHANGE, Permission.ASK, SqlKind.SCHEMA, Permission.ASK);
    /** どの操作でも、人に確認する。 */
    static final Map<SqlKind, Permission> ALWAYS_ASK = Map.of(SqlKind.READ, Permission.ASK, SqlKind.CHANGE, Permission.ASK,
            SqlKind.RISKY_CHANGE, Permission.ASK, SqlKind.SCHEMA, Permission.ASK);
    static final Map<SqlKind, Permission> READ_ONLY = Map.of(SqlKind.READ, Permission.ALLOW, SqlKind.CHANGE, Permission.DENY,
            SqlKind.RISKY_CHANGE, Permission.DENY, SqlKind.SCHEMA, Permission.DENY);
    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();

    /** Claude Codeの代わり。db-mcp setup が登録に使うコマンドだけを受け付ける。本物とは、ClaudeCodeE2eTest で試す。 */
    private static final String FAKE_CLAUDE = """
        #!/bin/sh
        [ "$1 $2 $3 $4 $5 $6 $8 $#" = "mcp add --scope user db-mcp -- serve 8" ] || exit 1
        printf '{"mcpServers": {"db-mcp": {"type": "stdio", "command": "%s", "args": ["%s"]}}}' "$7" "$8" > "$HOME/.claude.json"
        """;

    final Path root;
    /** claude コマンドのあるフォルダ。 */
    private final Path claudeDirectory;
    private TestHome dbmcp;

    /** DB MCP をまだ入れていないホーム。claude コマンドは、代わりのものを使う。 */
    UserHome(Path root) throws Exception {
        this(root, root.resolve("bin"));
        Path claude = Files.createDirectories(claudeDirectory).resolve("claude");
        Files.writeString(claude, FAKE_CLAUDE);
        Files.setPosixFilePermissions(claude, PosixFilePermissions.fromString("rwx------"));
    }

    /** DB MCP をまだ入れていないホーム。claudeDirectory にある claude コマンドを使う。 */
    UserHome(Path root, Path claudeDirectory) throws Exception {
        this.root = Files.createDirectories(root);
        this.claudeDirectory = claudeDirectory;
    }

    /** db-mcp setup を済ませ、ドライバの入手元を手元のリポジトリに変えたホーム。 */
    static UserHome installed(Path root) throws Exception {
        UserHome home = new UserHome(root);
        home.registerWithClaudeCode();
        Path repository = LocalRepository.build(root.resolve("repository"));
        Files.writeString(home.dbmcp().home.settings(), "[maven]\nrepository = \"" + repository.toUri() + "\"\n");
        return home;
    }

    /** db-mcp setup で、Claude Codeに登録する。 */
    void registerWithClaudeCode() throws Exception {
        try (Tty t = setup("--client", "claude-code")) {
            t.answer("行いますか", "");
            t.finish(0);
        }
    }

    /** まだ入れていないjarから、端末で db-mcp setup を動かす。 */
    Tty setup(String... arguments) throws Exception {
        List<String> c = new ArrayList<>(List.of(JAVA, "-jar", System.getProperty("db-mcp.test.jar"), "setup"));
        c.addAll(List.of(arguments));
        return new Tty(c, environment());
    }

    Path script() { return root.resolve(".db-mcp/bin/db-mcp"); }

    /** 端末で db-mcp を動かす。 */
    Tty dbmcp(String... arguments) throws Exception { return new Tty(command(arguments), environment()); }

    record Output(int exit, String out, String err) {}

    /** 端末でない所（AIのBashやスクリプト）から db-mcp を動かす。 */
    Output withoutTerminal(String... arguments) throws Exception {
        Path out = Files.createTempFile(root, "out", ".txt"), err = Files.createTempFile(root, "err", ".txt");
        ProcessBuilder b = new ProcessBuilder(command(arguments)).redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectOutput(out.toFile()).redirectError(err.toFile());
        Process p = start(b);
        if (!p.waitFor(60, TimeUnit.SECONDS)) throw new AssertionError("終わらない: " + List.of(arguments));
        return new Output(p.exitValue(), Files.readString(out), Files.readString(err));
    }

    Process start(ProcessBuilder b) throws Exception {
        b.environment().clear();
        b.environment().putAll(environment());
        return b.start();
    }

    List<String> command(String... arguments) {
        List<String> c = new ArrayList<>(List.of(script().toString()));
        c.addAll(List.of(arguments));
        return c;
    }

    Map<String, String> environment() {
        Map<String, String> e = new HashMap<>(Map.of("HOME", root.toString(), "TERM", "xterm", "LANG", "C.UTF-8", "PATH", claudeDirectory + ":/usr/bin:/bin"));
        // Javaは HOME ではなく、OSの利用者の情報からホームを決める
        e.put("JAVA_TOOL_OPTIONS", System.getenv().getOrDefault("JAVA_TOOL_OPTIONS", "") + " -Duser.home=" + root);
        return e;
    }

    /** 入れてある ~/.db-mcp。画面を通さずに準備するために使う。 */
    TestHome dbmcp() throws Exception {
        if (dbmcp == null) dbmcp = new TestHome(root.resolve(".db-mcp"));
        return dbmcp;
    }

    Path connectionFile(String name) throws Exception { return dbmcp().home.connectionConfig(name); }

    record Login(String user, String password) {}

    /** 画面を通さずに接続先を登録する。write が null なら、書き込み用のアカウントはない。 */
    void connection(String name, Environment environment, TestDb db, String url, Login read, Login write, Map<SqlKind, Permission> permissions) throws Exception {
        if (!Files.exists(dbmcp().home.driverConfig(db.profile))) dbmcp().driver(db, db.profile);
        dbmcp().toml(name, ConnectionConfig.create(name, environment, db.profile, url, account(read), write == null ? null : account(write), permissions).toToml());
        Entry e = dbmcp().store.connection(name);
        Vault vault = new Vault(dbmcp().home);
        if (read.password != null) vault.put(dbmcp().key, e.config(), Use.READ, read.password.toCharArray());
        if (write != null && write.password != null) vault.put(dbmcp().key, e.config(), Use.WRITE, write.password.toCharArray());
        new Approvals(dbmcp().home).approve(dbmcp().key, e);
    }

    private static Account account(Login l) { return new Account(l.user, l.password == null ? SecretKind.NONE : SecretKind.VAULT, List.of(), false); }

    /** 注文が20件入ったSQLite。 */
    static void sqliteOrders(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        TestDb.SQLITE.run("jdbc:sqlite:" + file, "", "", "CREATE TABLE orders (id integer PRIMARY KEY, memo text)", "CREATE VIEW v AS SELECT id FROM orders",
                "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 20) INSERT INTO orders SELECT i, 'メモ' || i FROM n");
    }

    /** 読むだけの利用者 reader と、管理者 sa のいるH2。 */
    static String h2(Path file) throws Exception {
        String url = "jdbc:h2:" + file;
        TestDb.H2.run(url, "sa", "admin-pw", "CREATE USER reader PASSWORD 'reader-pw'", "CREATE TABLE t (id int PRIMARY KEY, name varchar(20))",
                "INSERT INTO t VALUES (1, 'a')", "CREATE VIEW v AS SELECT id FROM t", "GRANT SELECT ON SCHEMA public TO reader");
        return url;
    }

    /** サーバーを通すH2。読み取り用アカウントで書き込めないことを試して、確認なしで読めるようにする。 */
    void h2Server(String name, Path file, Login read, Login write, Map<SqlKind, Permission> permissions) throws Exception {
        connection(name, Environment.DEVELOPMENT, TestDb.H2, h2(file) + ";AUTO_SERVER=TRUE", read, write, permissions);
        try (Tty t = dbmcp("doctor", name, "--write-test")) {
            t.answer("よいですか.*: ", "y");
            t.finish(0);
        }
    }

    /** 終わった呼び出しの記録。古い順。 */
    List<Map<String, Object>> log(String connection) throws Exception {
        List<Map<String, Object>> all = new ArrayList<>();
        for (Path f : files(dbmcp().home.logs())) {
            String text = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
            for (String line : text.substring(0, text.lastIndexOf('\n') + 1).lines().toList()) all.add(json(line));
        }
        return all.stream().filter(r -> connection.equals(r.get("connection")) && !r.containsKey("phase"))
                .sorted(Comparator.comparing(r -> r.get("time").toString())).toList();
    }

    static List<Path> files(Path directory) throws Exception {
        if (!Files.isDirectory(directory)) return List.of();
        try (Stream<Path> s = Files.walk(directory)) {
            return s.filter(p -> p.toString().endsWith(".jsonl")).sorted().toList();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(String text) { return Frames.JSON.readValue(text, Map.class); }
}
