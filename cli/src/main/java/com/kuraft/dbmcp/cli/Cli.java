package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Connections.Login;
import com.kuraft.dbmcp.cli.Connections.Template;
import com.kuraft.dbmcp.cli.Connections.Writing;
import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.config.ConnectionConfig.SecretKind;
import com.kuraft.dbmcp.core.config.Environment;
import com.kuraft.dbmcp.mcp.DbmcpServer;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import picocli.AutoComplete;
import picocli.CommandLine;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.MissingParameterException;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.MutuallyExclusiveArgsException;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;
import picocli.CommandLine.UnmatchedArgumentException;

/** The commands and arguments of db-mcp. What they do is left to other classes. */
@Command(name = "db-mcp", description = "An MCP server for reading and writing databases")
final class Cli implements Runnable {
    @Spec CommandSpec spec;
    @Option(names = {"-h", "--help"}, usageHelp = true, scope = ScopeType.INHERIT, description = "Show how to use the command") boolean help;
    @Option(names = "--version", versionHelp = true, description = "Show the version") boolean version;

    private Cli() {}

    static CommandLine commandLine(Context context) {
        CommandLine driver = new CommandLine(new DriverCommand())
                .addSubcommand(new DriverInstall(context)).addSubcommand(new DriverAdd(context)).addSubcommand(new DriverList(context));
        CommandLine connection = new CommandLine(new ConnectionCommand())
                .addSubcommand(new ConnectionAdd(context)).addSubcommand(new ConnectionWrite(context)).addSubcommand(new ConnectionList(context))
                .addSubcommand(new ConnectionRemove(context)).addSubcommand(new ConnectionPassword(context)).addSubcommand(new ConnectionReview(context));
        CommandLine root = new CommandLine(new Cli())
                .addSubcommand(new SetupCommand(context)).addSubcommand(driver).addSubcommand(connection)
                .addSubcommand(new DoctorCommand(context)).addSubcommand(new LogCommand(context)).addSubcommand(new Completion()).addSubcommand(new Serve(context));
        root.getCommandSpec().version(Main.VERSION);
        layOut(root);
        // Do not replace values that start with @ with the content of a file.
        root.setExpandAtFiles(false);
        return root.setOut(new PrintWriter(System.out, true)).setErr(new PrintWriter(System.err, true))
                .setParameterExceptionHandler((e, args) -> misused(e)).setExecutionExceptionHandler((e, command, parsed) -> failed(e, command.getErr()));
    }

    /** Without arguments, shows how to use the command. */
    @Override public void run() { spec.commandLine().usage(spec.commandLine().getOut()); }

    // ---- Text on the screen ----

    private static void layOut(CommandLine c) {
        c.getCommandSpec().usageMessage().sortOptions(false).sortSynopsis(false)
                .parameterListHeading("%nArguments:%n").optionListHeading("%nOptions:%n").commandListHeading("%nCommands:%n");
        c.getSubcommands().values().forEach(Cli::layOut);
    }

    private static int failed(Exception e, PrintWriter err) throws Exception {
        switch (e) {
            case Stop s -> err.println(s.getMessage());
            case DbmcpException d -> err.println(d.getMessage() + (d.command == null ? "" : "\nThis command can fix it: " + d.command));
            case IOException io -> err.println("Stopped because of a problem with a file or the network: " + io.getMessage());
            case InterruptedException i -> {}
            default -> throw e;
        }
        return 1;
    }

    private static int misused(ParameterException e) {
        CommandLine c = e.getCommandLine();
        c.getErr().println(problem(e) + "\n");
        c.usage(c.getErr());
        return 1;
    }

    /** Builds the message from the kind of mistake, so that all messages have the same style and name the argument as the user typed it. */
    private static String problem(ParameterException e) {
        if (e instanceof UnmatchedArgumentException u) {
            List<String> near = u.getSuggestions();
            return "Unknown argument: " + String.join(" ", u.getUnmatched()) + (near.isEmpty() ? "" : "\nSimilar: " + String.join(", ", near));
        }
        if (e instanceof MissingParameterException m) return "Missing argument: " + String.join(", ", m.getMissing().stream().map(Cli::label).toList());
        if (e instanceof MutuallyExclusiveArgsException) return "Some of these arguments cannot be used together";
        if (e.getArgSpec() != null && e.getValue() != null) return "Invalid value: " + label(e.getArgSpec()) + " " + e.getValue() + choices(e.getArgSpec());
        if (!e.getCommandLine().getSubcommands().isEmpty()) return "Give a command to run";
        return "The command is not written correctly: " + e.getMessage();
    }

    private static String choices(ArgSpec a) {
        return a.completionCandidates() == null ? "" : "\nAvailable values: " + String.join(", ", a.completionCandidates());
    }

    private static String label(ArgSpec a) { return a instanceof OptionSpec o ? o.longestName() : a.paramLabel(); }

    // ---- Commands ----

    /** A command that returns no value. Reports mistakes with exceptions. */
    private abstract static class Action implements Callable<Integer> {
        final Context context;

        Action(Context context) { this.context = context; }

        abstract void act() throws IOException, DbmcpException, InterruptedException;

        @Override public Integer call() throws Exception {
            act();
            return 0;
        }
    }

    @Command(name = "setup", description = "Register DB MCP with your apps so that they can use it")
    private static final class SetupCommand implements Callable<Integer> {
        private static final class Mode {
            @Option(names = "--check", description = "Look for missing settings. Changes nothing") boolean check;
            @Option(names = "--remove", description = "Remove the registration and settings. Keeps connections and passwords") boolean remove;
            @Option(names = "--yes", description = "Register without asking for confirmation. Also needs --client") boolean yes;
        }

        @Option(names = "--client", paramLabel = "<app>", split = ",", description = "The apps to register with: ${COMPLETION-CANDIDATES}. Separate several with commas. If omitted, you are asked. other prints settings to paste")
        Set<Setup.Client> clients = EnumSet.noneOf(Setup.Client.class);
        @ArgGroup Mode mode = new Mode();
        private final Context context;

        SetupCommand(Context context) { this.context = context; }

        @Override public Integer call() throws IOException {
            Setup setup = setup(context);
            if (mode.check) return setup.check(clients, System.out::println) ? 0 : 1;
            if (mode.remove) {
                setup.remove(clients, context.terminal());
            } else if (mode.yes) {
                if (clients.isEmpty()) throw new Stop("To use --yes, name the apps to register with in --client");
                return setup.install(clients, (question, fallback) -> true, System.out::println) ? 0 : 1;
            } else {
                Terminal t = context.terminal();
                return setup.install(clients.isEmpty() ? setup.choose(t) : clients, t::confirm, t::print) ? 0 : 1;
            }
            return 0;
        }
    }

    private static Setup setup(Context context) throws IOException {
        return new Setup(context.home(), System.getenv(), Path.of(System.getProperty("user.home")), Context.runningJar());
    }

    @Command(name = "driver", description = "Register JDBC drivers, or list them")
    private static final class DriverCommand {}

    @Command(name = "install", description = "Download a JDBC driver and register it")
    private static final class DriverInstall extends Action {
        @Parameters(paramLabel = "<name>", description = "A name shown by driver list, or group:artifact:version") String name;
        @Option(names = "--class", paramLabel = "<class>", description = "The class name of the driver. For products not shown by driver list, if the jar does not tell") String driverClass;

        DriverInstall(Context context) { super(context); }

        @Override void act() throws IOException { new Drivers(context.ready(), context.terminal()).install(name, driverClass); }
    }

    @Command(name = "add", description = "Register a jar that you already have")
    private static final class DriverAdd extends Action {
        @Parameters(paramLabel = "<jar>", arity = "1..*", description = "The jar of the driver, and any other jars it needs") List<Path> jars;
        @Option(names = "--name", paramLabel = "<name>", description = "The name for the driver. If omitted, you are asked") String name;
        @Option(names = "--class", paramLabel = "<class>", description = "The class name of the driver. If omitted, DB MCP looks in the jar, and asks if that does not settle it") String driverClass;

        DriverAdd(Context context) { super(context); }

        @Override void act() throws IOException { new Drivers(context.ready(), context.terminal()).add(jars, name, driverClass); }
    }

    @Command(name = "list", description = "List the registered drivers and the ones you can download")
    private static final class DriverList extends Action {
        DriverList(Context context) { super(context); }

        @Override void act() { Drivers.list(context.store(), System.out::println); }
    }

    @Command(name = "connection", description = "Add, change or list connections")
    private static final class ConnectionCommand {}

    /** A command that changes connections. */
    private abstract static class ConnectionAction extends Action {
        ConnectionAction(Context context) { super(context); }

        abstract void act(Connections connections) throws IOException, DbmcpException;

        @Override final void act() throws IOException, DbmcpException {
            Terminal t = context.terminal();
            act(new Connections(context.ready(), context.workerJar(), t));
        }
    }

    /** A command that changes a registered connection. */
    private abstract static class NamedConnectionAction extends ConnectionAction {
        @Parameters(paramLabel = "<name>", description = "The name of the connection") String name;

        NamedConnectionAction(Context context) { super(context); }
    }

    private static final String WRITE_HELP = "write-freely makes data changes without confirmation, write-carefully after confirmation. Both confirm risky changes and schema changes every time. ";

    /** The arguments for the write account, shared by connection add and connection write. */
    private static final class WriteAccount {
        @Option(names = "--write-user", paramLabel = "<user>", description = "The user name for writing") String user;
        @Option(names = "--write-secret", paramLabel = "<method>", description = "How to handle the password for writing. Same as --secret") SecretKind secret;
        @Option(names = "--write-secret-command", paramLabel = "<command>", arity = "1..*", description = "The command and arguments that print the password for writing") List<String> command;

        Login login() { return new Login(user, secret, command); }
    }

    @Command(name = "add", description = "Add a connection. Asks for any values you do not give, then asks you to confirm and to type the passwords")
    private static final class ConnectionAdd extends ConnectionAction {
        @Parameters(paramLabel = "<name>", arity = "0..1", description = "The name of the connection. The AI sees only this name") String name;
        @Option(names = "--environment", paramLabel = "<environment>", description = "${COMPLETION-CANDIDATES}") Environment environment;
        @Option(names = "--driver", paramLabel = "<driver>", description = "A name shown by driver list") String driver;
        @Option(names = "--url", paramLabel = "<URL>", description = "The connection URL, without user name and password") String url;
        @Option(names = "--file", paramLabel = "<file>", description = "The SQLite file. Use this instead of --url") String file;
        @Option(names = "--user", paramLabel = "<user>", description = "The user name for reading") String user;
        @Option(names = "--secret", paramLabel = "<method>", description = "How to handle the password for reading. vault: type it in the terminal and store it. command: take it from a command. none: no password") SecretKind secret;
        @Option(names = "--secret-command", paramLabel = "<command>", arity = "1..*", description = "The command and arguments that print the password for reading, for example:%n  op read op://dev/pg/password%nIf the command has an argument with the same name as one listed here, such as --secret, give only --secret command and type the command when asked") List<String> command;
        @Option(names = "--allow-unverified", negatable = true, description = "Read without confirmation even if the account might be able to write. With --no-allow-unverified, DB MCP asks before reading") Boolean allowUnverified;
        @Option(names = "--permissions", paramLabel = "<permissions>", description = "${COMPLETION-CANDIDATES}. " + WRITE_HELP + "Production allows only read-only") Template permissions;
        @Mixin WriteAccount write;

        ConnectionAdd(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException {
            c.add(new Connections.New(name, environment, driver, url, file, new Login(user, secret, command), allowUnverified, permissions, write.login()));
        }
    }

    @Command(name = "write", description = "Allow writes (not for production). Asks for any values you do not give, then asks you to confirm")
    private static final class ConnectionWrite extends NamedConnectionAction {
        @Option(names = "--permissions", paramLabel = "<permissions>", description = "${COMPLETION-CANDIDATES}. " + WRITE_HELP + "keep changes nothing") Writing permissions;
        @Mixin WriteAccount write;

        ConnectionWrite(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException { c.write(name, write.login(), permissions); }
    }

    @Command(name = "list", description = "List the connections")
    private static final class ConnectionList extends Action {
        ConnectionList(Context context) { super(context); }

        @Override void act() { Connections.list(context.store(), System.out::println); }
    }

    @Command(name = "remove", description = "Delete a connection and its stored passwords")
    private static final class ConnectionRemove extends NamedConnectionAction {
        ConnectionRemove(Context context) { super(context); }

        @Override void act(Connections c) throws IOException { c.remove(name); }
    }

    @Command(name = "password", description = "Enter the passwords again")
    private static final class ConnectionPassword extends NamedConnectionAction {
        ConnectionPassword(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException { c.password(name); }
    }

    @Command(name = "review", description = "Check what you changed in the settings by hand, and approve it for use")
    private static final class ConnectionReview extends NamedConnectionAction {
        ConnectionReview(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException { c.review(name); }
    }

    @Command(name = "doctor", description = "Check a connection and its permissions")
    private static final class DoctorCommand implements Callable<Integer> {
        @Parameters(paramLabel = "<name>", description = "The name of the connection") String name;
        @Option(names = "--write-test", description = "Create a temporary table, and test that writes are refused and can be rolled back (not for production)") boolean writeTest;
        private final Context context;

        DoctorCommand(Context context) { this.context = context; }

        @Override public Integer call() throws IOException, DbmcpException {
            if (!context.home().exists()) throw new Stop("DB MCP is not set up yet. Run db-mcp setup");
            Doctor doctor = new Doctor(context.store(), context.workerJar(), System.out::println);
            if (writeTest) return doctor.writeTest(name, context.terminal()) ? 0 : 1;
            Doctor.Account a = doctor.check(name);
            System.out.println();
            setup(context).check(Set.of(), System.out::println);
            return a == Doctor.Account.FAILED ? 1 : 0;
        }
    }

    @Command(name = "log", description = "Show the log of the SQL that was run")
    private static final class LogCommand extends Action {
        @Option(names = "--connection", paramLabel = "<name>", description = "Only the records of this connection") String connection;
        @Option(names = "--date", paramLabel = "<date>", description = "In the form 2026-12-24. If omitted, today") LocalDate date = LocalDate.now();
        @Option(names = "--count", paramLabel = "<count>", description = "Up to this many of the latest records. If omitted, 50") int count = 50;
        @Option(names = "--errors", description = "Only failures") boolean errors;

        LogCommand(Context context) { super(context); }

        @Override void act() throws IOException {
            if (count < 1) throw new Stop("--count must be 1 or more");
            LogView.show(context.home(), new LogView.Filter(connection, date, count, errors), System.out::println);
        }
    }

    @Command(name = "completion", description = "Print the completion script for bash and zsh. To use it:%nsource <(db-mcp completion)")
    private static final class Completion implements Runnable {
        @Spec CommandSpec spec;

        @Override public void run() {
            CommandLine out = spec.commandLine();
            out.getOut().print(AutoComplete.bash(spec.root().name(), spec.root().commandLine()));
            out.getOut().flush();
        }
    }

    @Command(name = "serve", description = "Run as an MCP server. The registered apps start this")
    private static final class Serve extends Action {
        Serve(Context context) { super(context); }

        @Override void act() throws IOException, InterruptedException {
            context.home().create();
            DbmcpServer.run(context.home(), context.workerJar(), Main.VERSION);
        }
    }
}
