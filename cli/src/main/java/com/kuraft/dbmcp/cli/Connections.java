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

/** db-mcp connection …. Asks only for the values that were not given as arguments, and always asks a person for the final confirmation. */
final class Connections {
    private static final String FREELY = "data changes without confirmation; confirm risky changes and schema changes every time";
    private static final String CAREFULLY = "confirm data changes too (you can allow them for a session); confirm risky changes and schema changes every time";

    /** The permissions when adding a connection. */
    enum Template {
        READ_ONLY("read-only", "Read only", null), WRITE_FREELY("write-freely", "For development: " + FREELY, Permission.ALLOW),
        WRITE_CAREFULLY("write-carefully", "Write carefully: " + CAREFULLY, Permission.ASK);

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

    /** The permissions for writing to add to a registered connection. */
    enum Writing {
        FREELY("write-freely", "Write freely: " + Connections.FREELY, Permission.ALLOW), CAREFULLY("write-carefully", "Write carefully: " + Connections.CAREFULLY, Permission.ASK), KEEP("keep", "Leave as it is", null);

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

    /** The account given as arguments. Asks for values that are null. Passwords are never taken as arguments, but always asked for in the terminal. */
    record Login(String user, SecretKind secret, List<String> command) {
        Login { user = stripped(user); }

        private boolean given() { return user != null || secret != null || command != null; }
    }

    /** The values for a new connection given as arguments. Asks for values that are null. */
    record New(String name, Environment environment, String driver, String url, String file, Login read, Boolean allowUnverified, Template permissions, Login write) {
        New {
            url = stripped(url);
            file = stripped(file);
        }
    }

    /** Removes white space around the value, as for an answer to a question. */
    private static String stripped(String given) { return given == null ? null : given.strip(); }

    /** Text to show for confirmation. Keeps line breaks, control characters and characters that change the text direction from faking what is shown. */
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

    /** The passwords that were typed. Erased after use. */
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
    private static final String NO_WRITE_ACCOUNT = "A write account cannot be registered, because the permissions are read-only";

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
        t.print("Adding a connection. Press Ctrl+C to stop at any time.");
        String name = value("<name>", given.name, "Name (the AI sees only this name, for example dev-orders)", x -> !ConnectionConfig.NAME.matcher(x).matches()
                ? "Use only letters, digits, - and _ (up to 63 characters)" : Files.exists(home.connectionConfig(x)) ? "This name is already registered" : null);
        Environment environment = given.environment != null ? given.environment
                : Environment.values()[t.choose("Environment", Arrays.stream(Environment.values()).map(e -> e.label).toList(), -1)];
        // No command sets up writing to production.
        if (environment == Environment.PRODUCTION && given.permissions != null && given.permissions != Template.READ_ONLY)
            throw new Stop("The environment is production, so --permissions can only be read-only");
        String driverName = driverName(given.driver);
        boolean sqlite = profile(driverName).equals("sqlite");
        // Report wrong arguments before downloading the driver.
        if (sqlite && (given.url != null || given.read.given() || given.write.given() || given.allowUnverified != null))
            throw new Stop("SQLite has no accounts, so give only --file for the connection");
        if (!sqlite && given.file != null) throw new Stop("--file is for SQLite. For " + driverName + ", give the connection with --url");
        if (given.url != null) usable("--url", given.url, Connections::urlProblem);
        if (given.file != null) usable("--file", given.file, Connections::sqliteProblem);
        checkSecret(Use.READ, given.read);
        checkSecret(Use.WRITE, given.write);
        if ((environment == Environment.PRODUCTION || given.permissions == Template.READ_ONLY) && given.write.given()) throw new Stop(NO_WRITE_ACCOUNT);
        DriverConfig driver = driver(driverName);
        String url = sqlite ? "jdbc:sqlite:" + sqliteFile(value("--file", given.file, "Location of the database file", Connections::sqliteProblem)) : url(driver, given.url);
        Account read = sqlite ? NO_ACCOUNT : readAccount(given);
        Template template = environment == Environment.PRODUCTION ? Template.READ_ONLY : given.permissions != null ? given.permissions
                : Template.values()[t.choose("Permissions (you can change them later)", Arrays.stream(Template.values()).map(x -> x.label).toList(), 0)];
        if (template == Template.READ_ONLY && given.write.given()) throw new Stop(NO_WRITE_ACCOUNT);
        Account write = template == Template.READ_ONLY ? null : writeAccount(sqlite, given.write);
        ConnectionConfig c = ConnectionConfig.create(name, environment, driver.name(), url, read, write, template.permissions());

        summary(c).forEach(t::print);
        if (!t.confirm("Register this connection?", false)) throw new Stop("Stopped. The connection was not registered");
        try (Passwords passwords = new Passwords()) {
            for (Use use : Use.values()) password(c, use, passwords);
            SecureFiles.write(home.connectionConfig(name), c.toToml());
            save(store.connection(name), passwords);
            t.print("");
            t.print("Registered: " + home.display(home.connectionConfig(name)));
            Doctor.Account result = given.allowUnverified != null ? new Doctor(store, workerJar, t::print).check(name) : verify(c, passwords);
            t.print("");
            t.print(result == Doctor.Account.FAILED ? "The registration is kept. After fixing the problem, check it with db-mcp doctor " + name
                    : "The connection is ready to use. You do not need to restart the app");
        }
    }

    /** Uses the value without asking if it was given as an argument. If it cannot be used, stops instead of asking again. */
    private String value(String option, String given, String question, Function<String, String> problem) {
        return given == null ? t.ask(question, null, problem) : usable(option, given, problem);
    }

    private static String usable(String option, String given, Function<String, String> problem) {
        String p = problem.apply(given);
        if (p != null) throw new Stop(option + ": " + p);
        return given;
    }

    private static List<String> summary(ConnectionConfig c) {
        List<String> r = new ArrayList<>(List.of("", "To be registered:", "  Name: " + c.name() + " (" + c.environment().label + ")", "  Driver: " + c.driver(), "  Connection: " + visible(c.url())));
        for (Use use : Use.values()) {
            Account a = c.account(use);
            if (a == null || a == NO_ACCOUNT) continue;
            r.add("  " + use.label + ": " + (a.user().isEmpty() ? "no user name" : visible(a.user())) + ", " + switch (a.secret()) {
                case VAULT -> "you type the password next";
                case COMMAND -> "password from a command: " + visible(String.join(" ", a.command()));
                case NONE -> "no password";
            });
        }
        r.add("  Permissions: " + permissions(c));
        if (c.read().allowUnverified()) r.add("  Reads without confirmation even if the account might be able to write");
        return r;
    }

    private static String permissions(ConnectionConfig c) {
        List<String> p = new ArrayList<>();
        c.permissions().forEach((k, v) -> p.add(k.label + "=" + v.key()));
        return String.join(", ", p);
    }

    private String url(DriverConfig driver, String given) {
        String example = Catalog.ALL.stream().filter(c -> c.driverClass().equals(driver.driverClass())).map(Catalog::urlExample).findFirst().orElse("jdbc:…");
        return value("--url", given, "Connection URL (for example " + example + ")", Connections::urlProblem);
    }

    private static String urlProblem(String x) {
        if (!x.startsWith("jdbc:")) return "Start with jdbc:";
        if (x.matches("(?i)jdbc:h2:.*\\.mv\\.db(;.*)?")) return "Remove .mv.db from the end of the H2 URL";
        List<String> p = ConnectionConfig.urlProblems(x);
        return p.isEmpty() ? null : p.getFirst().replaceFirst("\\. .*", "") + ". Remove it from the URL and register it as the account instead";
    }

    private Account readAccount(New given) {
        if (!given.read.given()) t.print("Next is the account for reading. If it is only allowed to SELECT, DB MCP can read without confirmation.");
        Account a = account(Use.READ, given.read);
        return new Account(a.user(), a.secret(), a.command(), Boolean.TRUE.equals(given.allowUnverified));
    }

    /** Connects to check. If it is not known whether the read account can write, asks how to find out and how to treat it. */
    private Doctor.Account verify(ConnectionConfig c, Passwords passwords) throws IOException, DbmcpException {
        Doctor doctor = new Doctor(store, workerJar, t::print);
        Doctor.Account result = doctor.check(c.name());
        if (result == Doctor.Account.UNKNOWN && c.environment() != Environment.PRODUCTION
                && t.confirm(c.write() != null ? "Use a temporary table to test that the read account cannot write?"
                        : "Also register an account that can create tables, to test with a temporary table that the read account cannot write?", false)) {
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

    /** Checks that this is really a SQLite file, so that a wrong location is not registered. */
    static String sqliteProblem(String text) {
        try {
            Path p = sqliteFile(text);
            if (p.toString().contains("?")) return "A file with ? in its name cannot be used";
            if (!Files.isRegularFile(p)) return "The file does not exist: " + p;
            if (Files.size(p) == 0) return null; // A database without any tables
            try (var in = Files.newInputStream(p)) {
                return new String(in.readNBytes(16), java.nio.charset.StandardCharsets.ISO_8859_1).equals("SQLite format 3\0") ? null
                        : "This is not a SQLite database, or it is encrypted: " + p;
            }
        } catch (IOException | java.nio.file.InvalidPathException e) {
            return "It cannot be read: " + e.getMessage();
        }
    }

    /** The name of a driver that is registered or can be downloaded. */
    private String driverName(String given) {
        if (given == null) return chooseDriver();
        if (installed(given) == null && Catalog.byName(given) == null)
            throw new Stop("--driver: " + given + " is not registered. Register it first with db-mcp driver add <jar>");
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

    /** If a driver that can be downloaded is not there yet, registers it here. */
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
            labels.add(d.name() + " (registered)");
        });
        for (Catalog c : Catalog.ALL)
            if (!names.contains(c.name())) {
                names.add(c.name());
                labels.add(c.label() + " (will be downloaded)");
            }
        t.print("To use another database, first register its jar with db-mcp driver add <jar>.");
        return names.get(t.choose("Driver", labels, -1));
    }

    private static void checkSecret(Use use, Login given) {
        if (given.command == null) return;
        if (given.secret != null && given.secret != SecretKind.COMMAND)
            throw new Stop(use.label + ": to take the password from a command, set the method for the password to command or leave it out");
        if (given.command.getFirst().isBlank()) throw new Stop(use.label + ": the command for the password is empty");
    }

    private Account account(Use use, Login given) {
        String label = use.label;
        checkSecret(use, given);
        String user = given.user != null ? given.user : t.ask(label + " user name (press Enter if there is none)", "", x -> null);
        SecretKind kind = given.command != null ? SecretKind.COMMAND : given.secret != null ? given.secret
                : SecretKind.values()[t.choose(label + " password", List.of("Type it in the terminal and store it encrypted", "Take it from another command (such as 1Password)", "No password"), 0)];
        return new Account(user, kind, kind != SecretKind.COMMAND ? List.of() : given.command != null ? given.command : askCommand(), false);
    }

    private List<String> askCommand() {
        List<String> command = new ArrayList<>();
        t.print("Type the command and its arguments one at a time. Press Enter on an empty line to finish.");
        while (true) {
            String part = t.ask(command.isEmpty() ? "Command" : "Argument " + command.size(), command.isEmpty() ? null : "", x -> null);
            if (part.isEmpty()) return List.copyOf(command);
            command.add(part);
        }
    }

    private Account writeAccount(boolean sqlite, Login given) {
        if (sqlite) return NO_ACCOUNT;
        if (!given.given()) t.print("Next is the account for writing. We recommend an account that can only change the tables it should.");
        return account(Use.WRITE, given);
    }

    /** Adds a write account to a registered connection. Changes only part of the file, to keep the comments and limits that the user wrote. */
    void write(String name, Login given, Writing chosen) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        Key key = key();
        new Approvals(home).check(key, e);
        ConnectionConfig c = e.config();
        Path file = home.connectionConfig(name);
        if (c.environment() == Environment.PRODUCTION)
            throw new Stop("The environment is production, so this command does not set up writing.\nIf you still want to write, add [write] to " + home.display(file)
                    + ", change [permissions], and run db-mcp connection review " + name);
        try (Passwords passwords = new Passwords()) {
            Account write = c.write();
            boolean sqlite = e.driver().profile().equals("sqlite");
            if (sqlite && given.given()) throw new Stop("SQLite has no accounts, so give only --permissions");
            if (write != null && given.given())
                throw new Stop("A write account is already registered. To change it, edit [write] in " + home.display(file) + " and run db-mcp connection review " + name);
            boolean added = write == null;
            if (added) write = writeAccount(sqlite, given);
            else t.print("A write account is already registered. Only the permissions will change.");
            Writing writing = chosen != null ? chosen : Writing.values()[t.choose("Permissions for writing", Arrays.stream(Writing.values()).map(x -> x.label).toList(), 0)];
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
                    throw new Stop("The settings file is written in an unusual way, so it could not be changed automatically. Nothing was changed.\nEdit " + home.display(file) + " by hand and run db-mcp connection review " + name);
                List<String> changes = new Approvals(home).differences(key, now);
                if (!changes.isEmpty()) {
                    t.print("Changes:");
                    changes.forEach(x -> t.print("  " + visible(x)));
                    if (!t.confirm("Use these settings?", false)) throw new Stop("Stopped. Nothing was changed");
                }
                if (!Approvals.fingerprint(store.connection(name)).equals(Approvals.fingerprint(now))) throw new Stop("The settings changed during the confirmation. Run the command again");
                save(now, passwords);
                kept = true;
            } finally {
                if (!kept) SecureFiles.write(file, before);
            }
        }
        t.print("Registered. You do not need to restart the app");
        new Doctor(store, workerJar, t::print).check(name);
    }

    /** The caller reads the file again to check that the result has the intended settings. */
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
        if (!t.confirm("Read without confirmation even though the account might be able to write?", false)) return;
        ConnectionConfig c = store.connection(name).config();
        Account r = new Account(c.read().user(), c.read().secret(), c.read().command(), true);
        SecureFiles.write(home.connectionConfig(name), c.withRead(r).toToml());
        new Approvals(home).approve(key(), store.connection(name));
        t.print("Set allow_unverified = true");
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
        if (all.isEmpty()) out.accept("There are no connections. Add one with db-mcp connection add");
        Approvals approvals = new Approvals(store.home());
        for (Entry e : all) {
            if (!e.usable()) {
                out.accept(e.name() + "  Cannot be used");
                e.problems().forEach(p -> out.accept("    " + p));
                continue;
            }
            String state = "";
            try {
                store.connection(e.name());
                approvals.check(Key.load(store.settings().keyFile()), e);
            } catch (DbmcpException x) {
                state = "  Cannot be used: " + x.getMessage() + (x.command == null ? "" : " → " + x.command);
            }
            out.accept(e.name() + "  " + e.config().environment().label + "  " + e.config().driver() + "  " + permissions(e.config()) + state);
        }
    }

    void remove(String name) throws IOException {
        if (!ConnectionConfig.NAME.matcher(name).matches() || !Files.exists(home.connectionConfig(name))) throw new Stop("There is no such connection: " + name);
        if (!t.confirm("Delete the settings and stored passwords of connection " + name + "?", false)) throw new Stop("Stopped. Nothing was deleted");
        Files.delete(home.connectionConfig(name));
        new Vault(home).remove(name);
        new Approvals(home).remove(name);
        t.print("Deleted: " + name);
    }

    void password(String name) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        boolean any = false;
        for (Use use : Use.values()) {
            if (e.config().account(use) == null || e.config().account(use).secret() != SecretKind.VAULT) continue;
            any = true;
            enter(e, use);
        }
        if (!any) throw new Stop("This connection is set not to store passwords");
        new Doctor(store, workerJar, t::print).check(name);
    }

    private void enter(Entry e, Use use) throws IOException, DbmcpException {
        try (Passwords p = new Passwords()) {
            password(e.config(), use, p);
            new Vault(home).put(key(), e.config(), use, p.values.get(use));
        }
        t.print("Stored");
    }

    /** Asks for the password if it is to be stored. Shows where it will be sent before the user types it. */
    private void password(ConnectionConfig c, Use use, Passwords passwords) {
        Account a = c.account(use);
        if (a == null || a.secret() != SecretKind.VAULT) return;
        t.print("The password will be sent to: " + visible(c.url()));
        passwords.put(use, t.password(use.label + (a.user().isEmpty() ? "" : " (" + visible(a.user()) + ")") + " password (not shown on the screen): "));
    }

    void review(String name) throws IOException, DbmcpException {
        Entry e = store.connection(name);
        Key key = key();
        Approvals approvals = new Approvals(home);
        List<String> changes = approvals.differences(key, e);
        if (changes.isEmpty()) {
            t.print("The settings are the same as the approved ones");
        } else {
            t.print("Differences from the approved settings:");
            changes.forEach(x -> t.print("  " + visible(x)));
            if (!t.confirm("Approve these settings?", false)) throw new Stop("Stopped. Connection " + name + " still cannot be used");
            // Do not approve anything that was changed while the user was looking at the screen.
            if (!Approvals.fingerprint(store.connection(name)).equals(Approvals.fingerprint(e))) throw new Stop("The settings changed during the confirmation. Run the command again");
            approvals.approve(key, e);
            t.print("Approved");
        }
        for (Use use : Use.values()) {
            if (e.config().account(use) == null || e.config().account(use).secret() != SecretKind.VAULT) continue;
            try {
                new Vault(home).get(key, e.config(), use);
            } catch (DbmcpException x) {
                t.print(x.getMessage() + ". Enter it again");
                enter(e, use);
            }
        }
    }
}
