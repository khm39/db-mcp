package com.kuraft.dbmcp.cli;

import static com.kuraft.dbmcp.core.config.Environment.DEVELOPMENT;
import static com.kuraft.dbmcp.core.config.Environment.PRODUCTION;
import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.UserHome.Login;
import com.kuraft.dbmcp.cli.UserHome.Output;
import com.kuraft.dbmcp.core.worker.TestDb;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 登録した接続先の手直し、承認、書き込みの用意。 */
class ConnectionChangeE2eTest {
    private static final Login RO = new Login("ro", "ro-secret-pw");

    @TempDir Path dir;
    UserHome home;
    Path file;

    @BeforeEach void install() throws Exception {
        home = UserHome.installed(dir.resolve("home"));
        file = home.connectionFile("dev-pg");
    }

    private void review(String name) throws Exception {
        try (Tty t = home.dbmcp("connection", "review", name)) {
            t.answer("承認しますか.*: ", "y");
            t.finish(0);
        }
    }

    private void postgres() throws Exception { home.connection("dev-pg", DEVELOPMENT, TestDb.PG, TestDb.PG.url(), RO, null, UserHome.READ_ONLY); }

    @Test void editedSettingsNeedApproval() throws Exception {
        postgres();
        assertEquals(0, home.withoutTerminal("doctor", "dev-pg").exit());
        Files.writeString(file, Files.readString(file) + "\n[limits]\nmax_rows = 5\n");
        Output stopped = home.withoutTerminal("doctor", "dev-pg");
        assertEquals(1, stopped.exit());
        assertTrue(stopped.out().contains("db-mcp connection review dev-pg"), stopped.out());

        try (Tty t = home.dbmcp("connection", "review", "dev-pg")) {
            t.expect("\\+ limits.max_rows = 5");
            t.answer("承認しますか.*: ", "y");
            t.finish(0);
        }
        Output fine = home.withoutTerminal("doctor", "dev-pg");
        assertEquals(0, fine.exit(), fine.out());
        assertTrue(fine.out().contains("おすすめ: Claude CodeのBashのサンドボックス"), fine.out());
    }

    private Tty write(String name, String user, String password, String choice, String reply) throws Exception {
        Tty t = home.dbmcp("connection", "write", name);
        t.answer("ユーザー名（.*: ", user);
        t.answer("番号 \\[1\\]: ", "");
        t.answer("番号 \\[1\\]: ", choice);
        t.answer("画面には出ません）: ", password);
        t.expect("\\+ write.user = " + user);
        t.answer("この設定にしますか.*: ", reply);
        return t;
    }

    @Test void writingKeepsWhatThePersonWrote() throws Exception {
        postgres();
        Files.writeString(file, "# 自分で書いた説明\n" + Files.readString(file).replaceFirst("\nchange = \"deny\"", "\nchange = \"deny\" # 注意") + "\n[limits]\nmax_rows = 5\n");
        review("dev-pg");
        String before = Files.readString(file);
        try (Tty t = write("dev-pg", "rw", "rw-secret-pw", "2", "n")) {
            t.finish(1);
        }
        assertEquals(before, Files.readString(file), "やめたら元のまま");

        try (Tty t = write("dev-pg", "rw", "rw-secret-pw", "2", "y")) {
            t.expect("書き込み用アカウントで接続できました");
            t.finish(0);
        }
        String after = Files.readString(file);
        assertTrue(after.startsWith("# 自分で書いた説明\n"), after);
        assertTrue(after.contains("\nchange = \"ask\" # 注意\n"), after);
        assertTrue(after.contains("\nmax_rows = 5\n"), after);
        assertTrue(after.contains("[write]\nuser = \"rw\""), after);

        try (Tty t = home.dbmcp("connection", "write", "dev-pg")) {
            t.expect("登録済みです");
            t.answer("番号 \\[1\\]: ", "3");
            t.finish(0);
        }
        assertEquals(after, Files.readString(file), "「今のまま変えない」では変わらない");
    }

    @Test void writingFromArguments() throws Exception {
        postgres();
        try (Tty t = home.dbmcp("connection", "write", "dev-pg", "--write-user", "rw", "--write-secret", "vault", "--permissions", "write-freely")) {
            t.answer("書き込み用（rw）のパスワード（画面には出ません）: ", "rw-secret-pw");
            t.answer("この設定にしますか.*: ", "y");
            t.expect("書き込み用アカウントで接続できました");
            t.finish(0);
        }
        assertTrue(Files.readString(file).contains("\nchange = \"allow\""));
        try (Tty t = home.dbmcp("connection", "write", "dev-pg", "--write-user", "other")) {
            t.expect("登録済みです。変えるときは");
            t.finish(1);
        }
    }

    @Test void h2WarnsThatSchemaChangesCannotBeUndone() throws Exception {
        home.connection("dev-h2", DEVELOPMENT, TestDb.H2, UserHome.h2(dir.resolve("h2db")), new Login("reader", "reader-pw"), null, UserHome.READ_ONLY);
        try (Tty t = write("dev-h2", "sa", "admin-pw", "1", "y")) {
            t.expect("表定義の変更は、この製品では取り消せません");
            t.finish(0);
        }
    }

    @Test void productionCannotBeMadeWritable() throws Exception {
        home.connection("prod", PRODUCTION, TestDb.PG, TestDb.PG.url(), RO, null, UserHome.READ_ONLY);
        try (Tty t = home.dbmcp("connection", "write", "prod")) {
            t.expect("環境が本番なので");
            t.finish(1);
        }
    }

    /** 名前を変えて写した設定は、承認とパスワードの入れ直しをするまで使えない。 */
    @Test void copiedSettingsNeedApprovalAndPassword() throws Exception {
        postgres();
        Files.writeString(home.connectionFile("prod"), Files.readString(file).replace("\"dev-pg\"", "\"prod\"").replace("\"development\"", "\"production\""));
        assertEquals(1, home.withoutTerminal("doctor", "prod").exit());
        try (Tty t = home.dbmcp("connection", "review", "prod")) {
            t.answer("承認しますか.*: ", "y");
            t.answer("画面には出ません）: ", "ro-secret-pw");
            t.finish(0);
        }
        Output o = home.withoutTerminal("doctor", "prod");
        assertEquals(0, o.exit(), o.out());
    }

    /** 設定を変えるコマンドは、AIがBashから動かしても働かない。 */
    @Test void changesNeedATerminal() throws Exception {
        postgres();
        String before = Files.readString(file);
        for (String command : new String[] {"write", "remove", "review"}) {
            Output o = home.withoutTerminal("connection", command, "dev-pg");
            assertEquals(1, o.exit(), command);
            assertTrue(o.err().contains("端末でだけ"), o.err());
        }
        Output all = home.withoutTerminal("connection", "add", "new", "--environment", "development", "--driver", "sqlite", "--file", "/tmp/a.db", "--permissions", "write-freely");
        assertEquals(1, all.exit(), "値がそろっていても、人の確認が要る");
        assertTrue(all.err().contains("端末でだけ"), all.err());
        assertEquals(before, Files.readString(file));
    }
}
