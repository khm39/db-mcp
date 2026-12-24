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

/** db-mcp connection add and driver, from downloading a driver until the connection is ready to use. */
class ConnectionAddE2eTest {
    @TempDir Path dir;
    UserHome home;

    @BeforeEach void install() throws Exception { home = UserHome.installed(dir.resolve("home")); }

    private Tty add(String name, String driver) throws Exception {
        Tty t = home.dbmcp("connection", "add");
        t.answer("Name \\(.*: ", name);
        t.answer("Number: ", "1");
        t.expect("Driver\n");
        t.choose(driver);
        return t;
    }

    /** Answers with the URL and account, and chooses "Read only" for the permissions. */
    private static void account(Tty t, String url, String user, String password) throws Exception {
        t.answer("Connection URL \\(.*: ", url);
        t.answer("user name \\(.*: ", user);
        t.answer("Number \\[1\\]: ", "");
        t.answer("Number \\[1\\]: ", "");
        t.answer("Register this connection\\?.*: ", "y");
        t.answer("not shown on the screen\\): ", password);
    }

    private void installH2() throws Exception {
        try (Tty t = home.dbmcp("driver", "install", "h2")) {
            t.answer("download and register it\\?.*: ", "y");
            t.finish(0);
        }
    }

    @Test void postgres() throws Exception {
        String url = TestDb.PG.url();
        try (Tty t = add("dev-pg", "PostgreSQL \\(will be downloaded\\)")) {
            t.answer("download and register it\\?.*: ", "y");
            t.answer("Connection URL \\(.*: ", url + "?user=ro&password=x");
            t.expect("looks like a password\\. Remove it from the URL");
            account(t, url, "ro", "ro-secret-pw");
            t.expect("The connection is ready to use");
            assertFalse(t.finish(0).contains("ro-secret-pw"), "the password is not shown on the screen");
        }
        assertTrue(home.withoutTerminal("connection", "list").out().contains("dev-pg"));
    }

    @Test void sqlite() throws Exception {
        Path db = dir.resolve("日本 語/app.db"), notDb = dir.resolve("not-a-db.db"), nothing = dir.resolve("nothing.db");
        UserHome.sqliteOrders(db);
        Files.writeString(notDb, "This is not a database");
        byte[] before = Files.readAllBytes(db);
        try (Tty t = add("dev-sqlite", "SQLite \\(will be downloaded\\)")) {
            t.answer("download and register it\\?.*: ", "y");
            t.answer("Location of the database file.*: ", nothing.toString());
            t.expect("The file does not exist");
            t.answer("Location of the database file.*: ", notDb.toString());
            t.expect("This is not a SQLite database");
            t.answer("Location of the database file.*: ", db.toString());
            t.answer("Number \\[1\\]: ", "2"); // Asks only for the permissions, not for an account
            t.answer("Register this connection\\?.*: ", "y");
            t.expect("Data changes can be rolled back if the row count does not match");
            t.expect("Verified that it cannot write");
            t.expect("The connection is ready to use");
            t.finish(0);
        }
        assertFalse(Files.exists(nothing));
        assertArrayEquals(before, Files.readAllBytes(db), "registering alone does not change the file");
    }

    @Test void h2FileWithReaderAndAdministrator() throws Exception {
        installH2();
        String url = UserHome.h2(dir.resolve("h2db"));
        Path file = dir.resolve("h2db.mv.db");
        byte[] before = Files.readAllBytes(file);
        try (Tty t = add("dev-h2", "h2 \\(registered\\)")) {
            account(t, url, "reader", "reader-pw");
            t.expect("Verified that it cannot write");
            t.expect("The connection is ready to use");
            t.finish(0);
        }
        try (Tty t = add("dev-h2sa", "h2 \\(registered\\)")) {
            account(t, url, "sa", "admin-pw");
            t.expect("This is an administrator account");
            t.answer("Read without confirmation even though .*: ", "n");
            t.expect("The connection is ready to use");
            t.finish(0);
        }
        assertArrayEquals(before, Files.readAllBytes(file), "reading alone does not change the file");
    }

    /** For H2 through a server, creates a temporary table to test that the account cannot write. */
    @Test void h2ServerWithWriteTest() throws Exception {
        installH2();
        String url = UserHome.h2(dir.resolve("h2server")) + ";AUTO_SERVER=TRUE";
        try (Tty t = add("dev-h2server", "h2 \\(registered\\)")) {
            account(t, url, "reader", "reader-pw");
            t.answer("Also register an account that can create tables.*: ", "y");
            t.answer("user name \\(.*: ", "sa");
            t.answer("Number \\[1\\]: ", "");
            t.answer("not shown on the screen\\): ", "admin-pw");
            t.answer("drop it after the test\\?.*: ", "y");
            t.expect("The connection is ready to use");
            t.finish(0);
        }
        try (Tty t = home.dbmcp("connection", "write", "dev-h2server")) { // The write account was registered for the test
            t.expect("already registered");
            t.answer("Number \\[1\\]: ", "");
            t.answer("Use these settings\\?.*: ", "y");
            t.finish(0);
        }
    }

    private Tty postgresFromArguments(String name, String url, String... more) throws Exception {
        List<String> all = new ArrayList<>(List.of("connection", "add", name, "--environment", "development", "--driver", "postgresql", "--url", url));
        all.addAll(List.of(more));
        return home.dbmcp(all.toArray(String[]::new));
    }

    /** If all values are given as arguments, asks only for one confirmation and the passwords. */
    @Test void everyValueFromArguments() throws Exception {
        try (Tty t = home.dbmcp("driver", "add", TestDb.PG.jarPath().toString(), "--name", "postgresql", "--class", "org.postgresql.Driver")) {
            t.answer("Register this jar\\?.*: ", "y");
            t.finish(0);
        }
        String url = TestDb.PG.url();
        String[] accounts = {"--user", "ro", "--secret", "vault", "--no-allow-unverified", "--permissions", "write-carefully", "--write-user", "rw", "--write-secret-command", "echo", "rw-secret-pw"};
        try (Tty t = postgresFromArguments("dev-pg", url, accounts)) {
            t.expect("Read account: ro, ");
            t.expect("Write account: rw, password from a command: echo rw-secret-pw");
            t.answer("Register this connection\\?.*: ", ""); // Typing nothing means not to register
            t.finish(1);
        }
        assertFalse(Files.exists(home.connectionFile("dev-pg")));
        try (Tty t = postgresFromArguments("dev-pg", url, accounts)) {
            t.answer("Register this connection\\?.*: ", "y");
            t.expect("The password will be sent to: " + Pattern.quote(url));
            t.answer("Read account \\(ro\\) password \\(not shown on the screen\\): ", "ro-secret-pw");
            t.expect("Connected with the write account");
            t.expect("The connection is ready to use");
            t.finish(0);
        }
        String file = Files.readString(home.connectionFile("dev-pg"));
        assertTrue(file.contains("\nchange = \"ask\"") && file.contains("allow_unverified = false"), file);
    }

    /** If an argument is wrong or contradicts another, does not ask again and registers nothing. */
    @Test void wrongArgumentsRegisterNothing() throws Exception {
        home.dbmcp().driver(TestDb.PG, "postgresql");
        home.dbmcp().driver(TestDb.SQLITE, "sqlite");
        String url = TestDb.PG.url();
        stops("looks like a password", postgresFromArguments("bad", url + "?password=x"));
        stops("give the connection with --url", postgresFromArguments("bad", url, "--file", "/tmp/a.db"));
        stops("A write account cannot be registered", postgresFromArguments("bad", url, "--user", "ro", "--secret", "none", "--permissions", "read-only", "--write-user", "rw"));
        stops("can only be read-only", home.dbmcp("connection", "add", "bad", "--environment", "production", "--permissions", "write-freely"));
        stops("Register it first with db-mcp driver add <jar>", home.dbmcp("connection", "add", "bad", "--environment", "development", "--driver", "oracle"));
        stops("give only --file", home.dbmcp("connection", "add", "bad", "--environment", "development", "--driver", "sqlite", "--user", "x"));
        stops("is not in the jar", home.dbmcp("driver", "add", TestDb.MY.jarPath().toString(), "--name", "mysql", "--class", "com.example.Driver"));
        stops("not a valid class name", home.dbmcp("driver", "add", TestDb.MY.jarPath().toString(), "--name", "mysql", "--class", "com/mysql/cj/jdbc/Driver"));
        stops("the command for the password is empty", postgresFromArguments("bad", url, "--user", "ro", "--secret-command", ""));
        // A driver that is not there yet is not downloaded before mistakes in the other arguments are reported.
        stops("--file is for SQLite", home.dbmcp("connection", "add", "bad", "--environment", "development", "--driver", "h2", "--file", "/tmp/a.db"));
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

    /** For a database that is not in the list, registers a local jar and uses it. */
    @Test void otherDatabaseFromLocalJar() throws Exception {
        try (Tty t = home.dbmcp("driver", "add", TestDb.MY.jarPath().toString())) {
            t.answer("Name for the driver.*: ", "mysql");
            t.answer("Register this jar\\?.*: ", "y");
            t.expect("not guaranteed to work");
            t.finish(0);
        }
        try (Tty t = add("dev-my", "mysql \\(registered\\)")) {
            account(t, TestDb.MY.url(), "ro", "ro-secret-pw");
            t.expect("The connection is ready to use");
            t.finish(0);
        }
    }
}
