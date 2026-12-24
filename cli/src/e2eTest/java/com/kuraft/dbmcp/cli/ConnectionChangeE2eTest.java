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

/** Editing a registered connection by hand, approving it, and setting up writes. */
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
            t.answer("Approve these settings\\?.*: ", "y");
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
            t.answer("Approve these settings\\?.*: ", "y");
            t.finish(0);
        }
        Output fine = home.withoutTerminal("doctor", "dev-pg");
        assertEquals(0, fine.exit(), fine.out());
        assertTrue(fine.out().contains("Recommended: with Claude Code's Bash sandbox"), fine.out());
    }

    private Tty write(String name, String user, String password, String choice, String reply) throws Exception {
        Tty t = home.dbmcp("connection", "write", name);
        t.answer("user name \\(.*: ", user);
        t.answer("Number \\[1\\]: ", "");
        t.answer("Number \\[1\\]: ", choice);
        t.answer("not shown on the screen\\): ", password);
        t.expect("\\+ write.user = " + user);
        t.answer("Use these settings\\?.*: ", reply);
        return t;
    }

    @Test void writingKeepsWhatThePersonWrote() throws Exception {
        postgres();
        Files.writeString(file, "# My own notes, 自分で書いた説明\n" + Files.readString(file).replaceFirst("\nchange = \"deny\"", "\nchange = \"deny\" # careful") + "\n[limits]\nmax_rows = 5\n");
        review("dev-pg");
        String before = Files.readString(file);
        try (Tty t = write("dev-pg", "rw", "rw-secret-pw", "2", "n")) {
            t.finish(1);
        }
        assertEquals(before, Files.readString(file), "stopping leaves the file as it was");

        try (Tty t = write("dev-pg", "rw", "rw-secret-pw", "2", "y")) {
            t.expect("Connected with the write account");
            t.finish(0);
        }
        String after = Files.readString(file);
        assertTrue(after.startsWith("# My own notes, 自分で書いた説明\n"), after);
        assertTrue(after.contains("\nchange = \"ask\" # careful\n"), after);
        assertTrue(after.contains("\nmax_rows = 5\n"), after);
        assertTrue(after.contains("[write]\nuser = \"rw\""), after);

        try (Tty t = home.dbmcp("connection", "write", "dev-pg")) {
            t.expect("already registered");
            t.answer("Number \\[1\\]: ", "3");
            t.finish(0);
        }
        assertEquals(after, Files.readString(file), "\"Leave as it is\" changes nothing");
    }

    @Test void writingFromArguments() throws Exception {
        postgres();
        try (Tty t = home.dbmcp("connection", "write", "dev-pg", "--write-user", "rw", "--write-secret", "vault", "--permissions", "write-freely")) {
            t.answer("Write account \\(rw\\) password \\(not shown on the screen\\): ", "rw-secret-pw");
            t.answer("Use these settings\\?.*: ", "y");
            t.expect("Connected with the write account");
            t.finish(0);
        }
        assertTrue(Files.readString(file).contains("\nchange = \"allow\""));
        try (Tty t = home.dbmcp("connection", "write", "dev-pg", "--write-user", "other")) {
            t.expect("already registered\\. To change it");
            t.finish(1);
        }
    }

    @Test void h2WarnsThatSchemaChangesCannotBeUndone() throws Exception {
        home.connection("dev-h2", DEVELOPMENT, TestDb.H2, UserHome.h2(dir.resolve("h2db")), new Login("reader", "reader-pw"), null, UserHome.READ_ONLY);
        try (Tty t = write("dev-h2", "sa", "admin-pw", "1", "y")) {
            t.expect("Schema changes cannot be rolled back in this product");
            t.finish(0);
        }
    }

    @Test void productionCannotBeMadeWritable() throws Exception {
        home.connection("prod", PRODUCTION, TestDb.PG, TestDb.PG.url(), RO, null, UserHome.READ_ONLY);
        try (Tty t = home.dbmcp("connection", "write", "prod")) {
            t.expect("The environment is production");
            t.finish(1);
        }
    }

    /** Settings copied under another name cannot be used until they are approved and the password is entered again. */
    @Test void copiedSettingsNeedApprovalAndPassword() throws Exception {
        postgres();
        Files.writeString(home.connectionFile("prod"), Files.readString(file).replace("\"dev-pg\"", "\"prod\"").replace("\"development\"", "\"production\""));
        assertEquals(1, home.withoutTerminal("doctor", "prod").exit());
        try (Tty t = home.dbmcp("connection", "review", "prod")) {
            t.answer("Approve these settings\\?.*: ", "y");
            t.answer("not shown on the screen\\): ", "ro-secret-pw");
            t.finish(0);
        }
        Output o = home.withoutTerminal("doctor", "prod");
        assertEquals(0, o.exit(), o.out());
    }

    /** Commands that change settings do not work even if the AI runs them from Bash. */
    @Test void changesNeedATerminal() throws Exception {
        postgres();
        String before = Files.readString(file);
        for (String command : new String[] {"write", "remove", "review"}) {
            Output o = home.withoutTerminal("connection", command, "dev-pg");
            assertEquals(1, o.exit(), command);
            assertTrue(o.err().contains("only in an interactive terminal"), o.err());
        }
        Output all = home.withoutTerminal("connection", "add", "new", "--environment", "development", "--driver", "sqlite", "--file", "/tmp/a.db", "--permissions", "write-freely");
        assertEquals(1, all.exit(), "even with all values given, a person has to confirm");
        assertTrue(all.err().contains("only in an interactive terminal"), all.err());
        assertEquals(before, Files.readString(file));
    }
}
