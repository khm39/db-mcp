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
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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

/** db-mcp のコマンドと引数。中身は、それぞれのクラスに任せる。 */
@Command(name = "db-mcp", description = "DBを読み書きするためのMCPサーバー")
final class Cli implements Runnable {
    @Spec CommandSpec spec;
    @Option(names = {"-h", "--help"}, usageHelp = true, scope = ScopeType.INHERIT, description = "使い方を表示する") boolean help;
    @Option(names = "--version", versionHelp = true, description = "版を表示する") boolean version;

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
        translate(root);
        // @ で始まる値を、ファイルの中身に置き換えさせない。
        root.setExpandAtFiles(false);
        return root.setOut(new PrintWriter(System.out, true)).setErr(new PrintWriter(System.err, true))
                .setParameterExceptionHandler((e, args) -> misused(e)).setExecutionExceptionHandler((e, command, parsed) -> failed(e, command.getErr()));
    }

    /** 引数なしなら、使い方を見せる。 */
    @Override public void run() { spec.commandLine().usage(spec.commandLine().getOut()); }

    // ---- 画面の文 ----

    private static void translate(CommandLine c) {
        c.getCommandSpec().usageMessage().sortOptions(false).sortSynopsis(false).synopsisHeading("使い方: ").synopsisSubcommandLabel("コマンド")
                .parameterListHeading("%n指定するもの:%n").optionListHeading("%nオプション:%n").commandListHeading("%nコマンド:%n");
        c.getSubcommands().values().forEach(Cli::translate);
    }

    private static int failed(Exception e, PrintWriter err) throws Exception {
        switch (e) {
            case Stop s -> err.println(s.getMessage());
            case DbmcpException d -> err.println(d.getMessage() + (d.command == null ? "" : "\n次のコマンドで直せます: " + d.command));
            case IOException io -> err.println("ファイルか通信の問題で、終わりました: " + io.getMessage());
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

    /** picocli の文は英語だけなので、間違いの種類から文を作る。 */
    private static String problem(ParameterException e) {
        if (e instanceof UnmatchedArgumentException u) {
            List<String> near = u.getSuggestions();
            return "知らない指定です: " + String.join(" ", u.getUnmatched()) + (near.isEmpty() ? "" : "\n近いもの: " + String.join("、", near));
        }
        if (e instanceof MissingParameterException m) return "足りない指定があります: " + String.join("、", m.getMissing().stream().map(Cli::label).toList());
        if (e instanceof MutuallyExclusiveArgsException) return "一緒には使えない指定があります";
        if (e.getArgSpec() != null && e.getValue() != null) return "値の形が違います: " + label(e.getArgSpec()) + " " + e.getValue() + choices(e.getArgSpec());
        if (!e.getCommandLine().getSubcommands().isEmpty()) return "続くコマンドを指定してください";
        return "コマンドの書き方が違います: " + e.getMessage();
    }

    private static String choices(ArgSpec a) {
        return a.completionCandidates() == null ? "" : "\n使える値: " + String.join("、", a.completionCandidates());
    }

    private static String label(ArgSpec a) { return a instanceof OptionSpec o ? o.longestName() : a.paramLabel(); }

    // ---- コマンド ----

    /** 値を返さないコマンド。間違いは例外で知らせる。 */
    private abstract static class Action implements Callable<Integer> {
        final Context context;

        Action(Context context) { this.context = context; }

        abstract void act() throws IOException, DbmcpException, InterruptedException;

        @Override public Integer call() throws Exception {
            act();
            return 0;
        }
    }

    @Command(name = "setup", description = "アプリに登録して、使えるようにする")
    private static final class SetupCommand implements Callable<Integer> {
        private static final class Mode {
            @Option(names = "--check", description = "足りない設定がないかを調べる。何も変えない") boolean check;
            @Option(names = "--remove", description = "登録と設定を外す。接続先とパスワードは残す") boolean remove;
            @Option(names = "--yes", description = "確認しないで登録する。--client も要る") boolean yes;
        }

        @Option(names = "--client", paramLabel = "<アプリ>", split = ",", description = "登録先: ${COMPLETION-CANDIDATES}。コンマで区切って複数書ける。なければ尋ねる。other は、貼り付ける設定を表示する")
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
                if (clients.isEmpty()) throw new Stop("--yes を使うときは、登録先を --client で指定してください");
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

    @Command(name = "driver", description = "JDBCドライバを登録する、一覧を見る")
    private static final class DriverCommand {}

    @Command(name = "install", description = "JDBCドライバをダウンロードして登録する")
    private static final class DriverInstall extends Action {
        @Parameters(paramLabel = "<名前>", description = "driver list に出る名前か、グループ:名前:版") String name;
        @Option(names = "--class", paramLabel = "<クラス>", description = "ドライバのクラス名。driver list にない製品で、jarから分からないときに使う") String driverClass;

        DriverInstall(Context context) { super(context); }

        @Override void act() throws IOException { new Drivers(context.ready(), context.terminal()).install(name, driverClass); }
    }

    @Command(name = "add", description = "手元のjarを登録する")
    private static final class DriverAdd extends Action {
        @Parameters(paramLabel = "<jar>", arity = "1..*", description = "ドライバのjarと、一緒に要るjar") List<Path> jars;
        @Option(names = "--name", paramLabel = "<名前>", description = "ドライバの名前。なければ尋ねる") String name;
        @Option(names = "--class", paramLabel = "<クラス>", description = "ドライバのクラス名。なければjarから探し、決まらなければ尋ねる") String driverClass;

        DriverAdd(Context context) { super(context); }

        @Override void act() throws IOException { new Drivers(context.ready(), context.terminal()).add(jars, name, driverClass); }
    }

    @Command(name = "list", description = "登録済みのドライバと、ダウンロードできるドライバの一覧")
    private static final class DriverList extends Action {
        DriverList(Context context) { super(context); }

        @Override void act() { Drivers.list(context.store(), System.out::println); }
    }

    @Command(name = "connection", description = "接続先を追加する、変える、一覧を見る")
    private static final class ConnectionCommand {}

    /** 接続先を変えるコマンド。 */
    private abstract static class ConnectionAction extends Action {
        ConnectionAction(Context context) { super(context); }

        abstract void act(Connections connections) throws IOException, DbmcpException;

        @Override final void act() throws IOException, DbmcpException {
            Terminal t = context.terminal();
            act(new Connections(context.ready(), context.workerJar(), t));
        }
    }

    /** 登録済みの接続先を変えるコマンド。 */
    private abstract static class NamedConnectionAction extends ConnectionAction {
        @Parameters(paramLabel = "<名前>", description = "接続先の名前") String name;

        NamedConnectionAction(Context context) { super(context); }
    }

    private static final String WRITE_HELP = "データの変更を、write-freely は確認なしで、write-carefully は確認してから行う。危険な変更と表定義の変更は、どちらも毎回確認する。";

    /** connection add と connection write で同じ、書き込み用アカウントの指定。 */
    private static final class WriteAccount {
        @Option(names = "--write-user", paramLabel = "<ユーザー名>", description = "書き込み用のユーザー名") String user;
        @Option(names = "--write-secret", paramLabel = "<方法>", description = "書き込み用のパスワードの扱い。--secret と同じ") SecretKind secret;
        @Option(names = "--write-secret-command", paramLabel = "<コマンド>", arity = "1..*", description = "書き込み用のパスワードを取り出すコマンドと引数") List<String> command;

        Login login() { return new Login(user, secret, command); }
    }

    @Command(name = "add", description = "接続先を追加する。指定しなかった値は尋ねる。最後に、内容の確認とパスワードの入力を求める")
    private static final class ConnectionAdd extends ConnectionAction {
        @Parameters(paramLabel = "<名前>", arity = "0..1", description = "接続先の名前。AIにはこの名前だけが見える") String name;
        @Option(names = "--environment", paramLabel = "<環境>", description = "${COMPLETION-CANDIDATES}") Environment environment;
        @Option(names = "--driver", paramLabel = "<ドライバ>", description = "driver list に出る名前") String driver;
        @Option(names = "--url", paramLabel = "<URL>", description = "接続URL。ユーザー名とパスワードは含めない") String url;
        @Option(names = "--file", paramLabel = "<ファイル>", description = "SQLiteのファイル。--url の代わりに使う") String file;
        @Option(names = "--user", paramLabel = "<ユーザー名>", description = "読み取り用のユーザー名") String user;
        @Option(names = "--secret", paramLabel = "<方法>", description = "読み取り用のパスワードの扱い。vault は端末で入力して保管、command はコマンドから取り出す、none はパスワードなし") SecretKind secret;
        @Option(names = "--secret-command", paramLabel = "<コマンド>", arity = "1..*", description = "読み取り用のパスワードを取り出すコマンドと引数。例: op read op://dev/pg/password。--secret のように、ここにあるのと同じ名前の引数を含むコマンドは、--secret command だけを指定し、尋ねられてから入力する") List<String> command;
        @Option(names = "--allow-unverified", negatable = true, description = "書き込めないと確かめられないアカウントでも、確認なしで読む。--no-allow-unverified なら読む前に確認する") Boolean allowUnverified;
        @Option(names = "--permissions", paramLabel = "<権限>", description = "${COMPLETION-CANDIDATES}。" + WRITE_HELP + "本番では read-only だけ") Template permissions;
        @Mixin WriteAccount write;

        ConnectionAdd(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException {
            c.add(new Connections.New(name, environment, driver, url, file, new Login(user, secret, command), allowUnverified, permissions, write.login()));
        }
    }

    @Command(name = "write", description = "書き込めるようにする（本番を除く）。指定しなかった値は尋ね、最後に確認を求める")
    private static final class ConnectionWrite extends NamedConnectionAction {
        @Option(names = "--permissions", paramLabel = "<権限>", description = "${COMPLETION-CANDIDATES}。" + WRITE_HELP + "keep は今のまま変えない") Writing permissions;
        @Mixin WriteAccount write;

        ConnectionWrite(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException { c.write(name, write.login(), permissions); }
    }

    @Command(name = "list", description = "接続先の一覧")
    private static final class ConnectionList extends Action {
        ConnectionList(Context context) { super(context); }

        @Override void act() { Connections.list(context.store(), System.out::println); }
    }

    @Command(name = "remove", description = "接続先と、保管したパスワードを消す")
    private static final class ConnectionRemove extends NamedConnectionAction {
        ConnectionRemove(Context context) { super(context); }

        @Override void act(Connections c) throws IOException { c.remove(name); }
    }

    @Command(name = "password", description = "パスワードを入れ直す")
    private static final class ConnectionPassword extends NamedConnectionAction {
        ConnectionPassword(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException { c.password(name); }
    }

    @Command(name = "review", description = "手で直した設定の違いを確かめ、使えるようにする")
    private static final class ConnectionReview extends NamedConnectionAction {
        ConnectionReview(Context context) { super(context); }

        @Override void act(Connections c) throws IOException, DbmcpException { c.review(name); }
    }

    @Command(name = "doctor", description = "接続と権限を調べる")
    private static final class DoctorCommand implements Callable<Integer> {
        @Parameters(paramLabel = "<名前>", description = "接続先の名前") String name;
        @Option(names = "--write-test", description = "使い捨ての表を作り、書き込みの拒否と取り消しを試す（本番を除く）") boolean writeTest;
        private final Context context;

        DoctorCommand(Context context) { this.context = context; }

        @Override public Integer call() throws IOException, DbmcpException {
            if (!context.home().exists()) throw new Stop("まだ使う準備ができていません。db-mcp setup を実行してください");
            Doctor doctor = new Doctor(context.store(), context.workerJar(), System.out::println);
            if (writeTest) return doctor.writeTest(name, context.terminal()) ? 0 : 1;
            Doctor.Account a = doctor.check(name);
            System.out.println();
            setup(context).check(Set.of(), System.out::println);
            return a == Doctor.Account.FAILED ? 1 : 0;
        }
    }

    @Command(name = "log", description = "実行したSQLの記録を見る")
    private static final class LogCommand extends Action {
        @Option(names = "--connection", paramLabel = "<名前>", description = "この接続先の記録だけ") String connection;
        @Option(names = "--date", paramLabel = "<日付>", description = "2026-12-24 の形。なければ今日") LocalDate date = LocalDate.now();
        @Option(names = "--count", paramLabel = "<件数>", description = "新しいものから、この件数まで。なければ50件") int count = 50;
        @Option(names = "--errors", description = "失敗だけ") boolean errors;

        LogCommand(Context context) { super(context); }

        @Override void act() throws IOException {
            if (count < 1) throw new Stop("--count は1以上にしてください");
            LogView.show(context.home(), new LogView.Filter(connection, date, count, errors), System.out::println);
        }
    }

    @Command(name = "completion", description = "bashとzshの補完を出力する。使うときは source <(db-mcp completion)")
    private static final class Completion implements Runnable {
        @Spec CommandSpec spec;

        @Override public void run() {
            CommandLine out = spec.commandLine();
            // picocli は paramLabel を変数の名前にも使うが、シェルの変数の名前に日本語は使えない。
            String script = Pattern.compile("\\P{ASCII}+(?=_(option|pos_param)_args)").matcher(AutoComplete.bash(spec.root().name(), spec.root().commandLine()))
                    .replaceAll(m -> m.group().chars().mapToObj(c -> "u%04x".formatted(c)).collect(Collectors.joining()));
            out.getOut().print(script);
            out.getOut().flush();
        }
    }

    @Command(name = "serve", description = "MCPサーバーとして動く。登録したアプリが起動する")
    private static final class Serve extends Action {
        Serve(Context context) { super(context); }

        @Override void act() throws IOException, InterruptedException {
            context.home().create();
            DbmcpServer.run(context.home(), context.workerJar(), Main.VERSION);
        }
    }
}
