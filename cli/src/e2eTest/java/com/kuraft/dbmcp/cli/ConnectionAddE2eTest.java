package com.kuraft.dbmcp.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** db-mcp connection add と driver。ドライバのダウンロードから、使えるようになるまで。 */
class ConnectionAddE2eTest {
    @TempDir Path dir;
    UserHome home;

    @BeforeEach void install() throws Exception { home = UserHome.installed(dir.resolve("home")); }

    private Tty add(String name, String driver) throws Exception {
        Tty t = home.dbmcp("connection", "add");
        t.answer("名前（.*: ", name);
        t.answer("番号: ", "1");
        t.expect("ドライバ\n");
        t.choose(driver);
        return t;
    }

    /** URLとアカウントを答え、権限は「読み取りだけ」にする。 */
    private static void account(Tty t, String url, String user, String password) throws Exception {
        t.answer("接続URL（.*: ", url);
        t.answer("ユーザー名（.*: ", user);
        t.answer("番号 \\[1\\]: ", "");
        t.answer("番号 \\[1\\]: ", "");
        t.answer("この接続先を登録しますか.*: ", "y");
        t.answer("画面には出ません）: ", password);
    }

    private void installH2() throws Exception {
        try (Tty t = home.dbmcp("driver", "install", "h2")) {
            t.answer("ダウンロードして登録しますか.*: ", "y");
            t.finish(0);
        }
    }

    @Test void postgres() throws Exception {
        String url = TestDb.PG.url();
        try (Tty t = add("dev-pg", "PostgreSQL（ダウンロードする）")) {
            t.answer("ダウンロードして登録しますか.*: ", "y");
            t.answer("接続URL（.*: ", url + "?user=ro&password=x");
            t.expect("パスワードらしい項目");
            account(t, url, "ro", "ro-secret-pw");
            t.expect("使えるようになりました");
            assertFalse(t.finish(0).contains("ro-secret-pw"), "パスワードを画面に出さない");
        }
        assertTrue(home.withoutTerminal("connection", "list").out().contains("dev-pg"));
    }

    @Test void sqlite() throws Exception {
        Path db = dir.resolve("日本 語/app.db"), notDb = dir.resolve("not-a-db.db"), nothing = dir.resolve("nothing.db");
        UserHome.sqliteOrders(db);
        Files.writeString(notDb, "これはDBではない");
        byte[] before = Files.readAllBytes(db);
        try (Tty t = add("dev-sqlite", "SQLite（ダウンロードする）")) {
            t.answer("ダウンロードして登録しますか.*: ", "y");
            t.answer("DBのファイルの場所.*: ", nothing.toString());
            t.expect("ファイルがありません");
            t.answer("DBのファイルの場所.*: ", notDb.toString());
            t.expect("SQLiteのDBではないか");
            t.answer("DBのファイルの場所.*: ", db.toString());
            t.answer("番号 \\[1\\]: ", "2"); // アカウントは尋ねず、権限のひな型だけ
            t.answer("この接続先を登録しますか.*: ", "y");
            t.expect("データの変更は、件数が合わなければ取り消せます");
            t.expect("書き込めないことを確かめました");
            t.expect("使えるようになりました");
            t.finish(0);
        }
        assertFalse(Files.exists(nothing));
        assertArrayEquals(before, Files.readAllBytes(db), "登録しただけでは、ファイルは変わらない");
    }

    @Test void h2FileWithReaderAndAdministrator() throws Exception {
        installH2();
        String url = UserHome.h2(dir.resolve("h2db"));
        Path file = dir.resolve("h2db.mv.db");
        byte[] before = Files.readAllBytes(file);
        try (Tty t = add("dev-h2", "h2（登録済み）")) {
            account(t, url, "reader", "reader-pw");
            t.expect("書き込めないことを確かめました");
            t.expect("使えるようになりました");
            t.finish(0);
        }
        try (Tty t = add("dev-h2sa", "h2（登録済み）")) {
            account(t, url, "sa", "admin-pw");
            t.expect("管理者のアカウントです");
            t.answer("確認なしで読めるようにしますか.*: ", "n");
            t.expect("使えるようになりました");
            t.finish(0);
        }
        assertArrayEquals(before, Files.readAllBytes(file), "読むだけなら、ファイルは変わらない");
    }

    /** サーバーを通すH2では、使い捨ての表を作って、書き込めないことを試す。 */
    @Test void h2ServerWithWriteTest() throws Exception {
        installH2();
        String url = UserHome.h2(dir.resolve("h2server")) + ";AUTO_SERVER=TRUE";
        try (Tty t = add("dev-h2server", "h2（登録済み）")) {
            account(t, url, "reader", "reader-pw");
            t.answer("アカウントも登録しますか.*: ", "y");
            t.answer("ユーザー名（.*: ", "sa");
            t.answer("番号 \\[1\\]: ", "");
            t.answer("画面には出ません）: ", "admin-pw");
            t.answer("よいですか.*: ", "y");
            t.expect("使えるようになりました");
            t.finish(0);
        }
        try (Tty t = home.dbmcp("connection", "write", "dev-h2server")) { // 試すときに、書き込み用のアカウントも登録した
            t.expect("登録済みです");
            t.answer("番号 \\[1\\]: ", "");
            t.answer("この設定にしますか.*: ", "y");
            t.finish(0);
        }
    }

    private Tty postgresFromArguments(String name, String url, String... more) throws Exception {
        List<String> all = new ArrayList<>(List.of("connection", "add", name, "--environment", "development", "--driver", "postgresql", "--url", url));
        all.addAll(List.of(more));
        return home.dbmcp(all.toArray(String[]::new));
    }

    /** 値をすべて引数で渡すと、尋ねるのは確認1回とパスワードだけ。 */
    @Test void everyValueFromArguments() throws Exception {
        try (Tty t = home.dbmcp("driver", "add", TestDb.PG.jarPath().toString(), "--name", "postgresql", "--class", "org.postgresql.Driver")) {
            t.answer("このjarを登録しますか.*: ", "y");
            t.finish(0);
        }
        String url = TestDb.PG.url();
        String[] accounts = {"--user", "ro", "--secret", "vault", "--no-allow-unverified", "--permissions", "write-carefully", "--write-user", "rw", "--write-secret-command", "echo", "rw-secret-pw"};
        try (Tty t = postgresFromArguments("dev-pg", url, accounts)) {
            t.expect("読み取り用のアカウント: ro、");
            t.expect("書き込み用のアカウント: rw、パスワードはコマンドから取り出す: echo rw-secret-pw");
            t.answer("この接続先を登録しますか.*: ", ""); // 何も打たなければ、登録しない
            t.finish(1);
        }
        assertFalse(Files.exists(home.connectionFile("dev-pg")));
        try (Tty t = postgresFromArguments("dev-pg", url, accounts)) {
            t.answer("この接続先を登録しますか.*: ", "y");
            t.expect("送り先: " + Pattern.quote(url));
            t.answer("読み取り用（ro）のパスワード（画面には出ません）: ", "ro-secret-pw");
            t.expect("書き込み用アカウントで接続できました");
            t.expect("使えるようになりました");
            t.finish(0);
        }
        String file = Files.readString(home.connectionFile("dev-pg"));
        assertTrue(file.contains("\nchange = \"ask\"") && file.contains("allow_unverified = false"), file);
    }

    /** 引数の値がおかしいときや食い違うときは、尋ね直さず、何も登録しない。 */
    @Test void wrongArgumentsRegisterNothing() throws Exception {
        home.dbmcp().driver(TestDb.PG, "postgresql");
        home.dbmcp().driver(TestDb.SQLITE, "sqlite");
        String url = TestDb.PG.url();
        stops("パスワードらしい項目", postgresFromArguments("bad", url + "?password=x"));
        stops("--file で|--url で", postgresFromArguments("bad", url, "--file", "/tmp/a.db"));
        stops("書き込み用のアカウントは登録できません", postgresFromArguments("bad", url, "--user", "ro", "--secret", "none", "--permissions", "read-only", "--write-user", "rw"));
        stops("read-only だけ", home.dbmcp("connection", "add", "bad", "--environment", "production", "--permissions", "write-freely"));
        stops("driver add <jar> で登録", home.dbmcp("connection", "add", "bad", "--environment", "development", "--driver", "oracle"));
        stops("--file だけで", home.dbmcp("connection", "add", "bad", "--environment", "development", "--driver", "sqlite", "--user", "x"));
        stops("jarの中にありません", home.dbmcp("driver", "add", TestDb.MY.jarPath().toString(), "--name", "mysql", "--class", "com.example.Driver"));
        stops("クラス名の形が違います", home.dbmcp("driver", "add", TestDb.MY.jarPath().toString(), "--name", "mysql", "--class", "com/mysql/cj/jdbc/Driver"));
        stops("コマンドが空です", postgresFromArguments("bad", url, "--user", "ro", "--secret-command", ""));
        // まだないドライバは、ほかの引数の間違いを知らせるまでダウンロードしない。
        stops("--file はSQLite用", home.dbmcp("connection", "add", "bad", "--environment", "development", "--driver", "h2", "--file", "/tmp/a.db"));
        assertFalse(Files.exists(home.connectionFile("bad")));
        assertFalse(Files.exists(home.dbmcp().home.driverConfig("mysql")));
        assertFalse(Files.exists(home.dbmcp().home.driverConfig("h2")));
    }

    private static void stops(String reason, Tty terminal) throws Exception {
        try (terminal) {
            terminal.expect(reason);
            terminal.finish(1);
        }
    }

    /** 一覧にないDBは、手元のjarを登録して使う。 */
    @Test void otherDatabaseFromLocalJar() throws Exception {
        try (Tty t = home.dbmcp("driver", "add", TestDb.MY.jarPath().toString())) {
            t.answer("ドライバの名前.*: ", "mysql");
            t.answer("このjarを登録しますか.*: ", "y");
            t.expect("動くことを保証していません");
            t.finish(0);
        }
        try (Tty t = add("dev-my", "mysql（登録済み）")) {
            account(t, TestDb.MY.url(), "ro", "ro-secret-pw");
            t.expect("使えるようになりました");
            t.finish(0);
        }
    }
}
