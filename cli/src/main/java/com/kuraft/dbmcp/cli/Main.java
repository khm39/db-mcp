package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.config.ConfigStore;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.core.config.SecureFiles;
import com.kuraft.dbmcp.mcp.DbmcpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** コマンドの入口。 */
public final class Main {
    static final String VERSION = "0.3.1";
    private static final String HELP = """
        DB MCP %s  DBを読み書きするためのMCPサーバー

          db-mcp setup [--check | --remove]     Claude Codeへの登録と設定をまとめて行う
          db-mcp driver install <名前>          JDBCドライバをダウンロードして登録する
          db-mcp driver add <jar>…              手元のjarを登録する
          db-mcp driver list                    ドライバの一覧
          db-mcp connection add                 接続先を追加する
          db-mcp connection write <名前>        書き込めるようにする（本番を除く）
          db-mcp connection list                接続先の一覧
          db-mcp connection remove <名前>       接続先と、保管したパスワードを消す
          db-mcp connection password <名前>     パスワードを入れ直す
          db-mcp connection review <名前>      手で直した設定の違いを確かめ、使えるようにする
          db-mcp doctor <名前> [--write-test]   接続と権限を調べる
          db-mcp log [--connection <名前>] [--date 2026-12-24] [--count 50] [--errors]
          db-mcp serve                          MCPサーバーとして動く（Claude Codeが起動する）
        """.formatted(VERSION);

    private Main() {}

    public static void main(String[] args) {
        int exit;
        try {
            exit = run(List.of(args), Home.standard());
        } catch (Stop e) {
            System.err.println(e.getMessage());
            exit = 1;
        } catch (DbmcpException e) {
            System.err.println(e.getMessage() + (e.command == null ? "" : "\n次のコマンドで直せます: " + e.command));
            exit = 1;
        } catch (IOException e) {
            System.err.println("ファイルか通信の問題で、終わりました: " + e.getMessage());
            exit = 1;
        } catch (InterruptedException e) {
            exit = 1;
        }
        System.out.flush();
        System.exit(exit);
    }

    private static int run(List<String> args, Home home) throws IOException, DbmcpException, InterruptedException {
        ConfigStore store = new ConfigStore(home);
        String command = args.isEmpty() ? "help" : args.getFirst();
        List<String> rest = args.isEmpty() ? List.of() : args.subList(1, args.size());
        String sub = rest.isEmpty() ? "" : rest.getFirst();
        switch (command) {
            case "serve" -> {
                home.create();
                DbmcpServer.run(home, workerJar(home), VERSION);
            }
            case "setup" -> {
                Setup setup = setup(home);
                switch (sub) {
                    case "" -> setup.install(terminal());
                    case "--check" -> {
                        return setup.check(System.out::println) ? 0 : 1;
                    }
                    case "--remove" -> setup.remove(terminal());
                    default -> throw usage();
                }
            }
            case "driver" -> {
                switch (sub) {
                    case "list" -> new Drivers(store, printer()).list();
                    case "install" -> new Drivers(ready(store), terminal()).install(one(rest));
                    case "add" -> {
                        if (rest.size() < 2) throw usage();
                        new Drivers(ready(store), terminal()).add(rest.subList(1, rest.size()));
                    }
                    default -> throw usage();
                }
            }
            case "connection" -> {
                if (sub.equals("list")) {
                    Connections.list(store, System.out::println);
                    return 0;
                }
                Terminal t = terminal();
                Connections c = new Connections(ready(store), workerJar(home), t);
                switch (sub) {
                    case "add" -> c.add();
                    case "write" -> c.write(one(rest));
                    case "remove" -> c.remove(one(rest));
                    case "password" -> c.password(one(rest));
                    case "review" -> c.review(one(rest));
                    default -> throw usage();
                }
            }
            case "doctor" -> {
                if (sub.isEmpty() || sub.startsWith("-")) throw usage();
                if (!Files.isDirectory(home.root())) throw new Stop("まだ使う準備ができていません。db-mcp setup を実行してください");
                Doctor doctor = new Doctor(store, workerJar(home), System.out::println);
                if (rest.equals(List.of(sub, "--write-test"))) return doctor.writeTest(sub, terminal()) ? 0 : 1;
                if (rest.size() != 1) throw usage();
                Doctor.Account a = doctor.check(sub);
                System.out.println();
                setup(home).check(System.out::println);
                return a == Doctor.Account.FAILED ? 1 : 0;
            }
            case "log" -> LogView.show(home, rest, System.out::println);
            case "version", "--version" -> System.out.println(VERSION);
            case "help", "--help", "-h" -> System.out.print(HELP);
            default -> throw usage();
        }
        return 0;
    }

    private static Setup setup(Home home) { return new Setup(home, System.getenv(), Path.of(System.getProperty("user.home")), runningJar()); }

    private static Stop usage() { return new Stop("コマンドの書き方が違います。\n\n" + HELP); }

    private static String one(List<String> rest) {
        if (rest.size() != 2) throw usage();
        return rest.get(1);
    }

    private static ConfigStore ready(ConfigStore store) throws IOException {
        store.home().create();
        return store;
    }

    /** 設定を変えるコマンドは、人が端末で打ったときだけ動かす。 */
    private static Terminal terminal() {
        Terminal t = Terminal.real();
        if (t == null) throw new Stop("このコマンドは、対話できる端末でだけ動きます。自分の端末で打ってください");
        return t;
    }

    private static Terminal printer() {
        return new Terminal() {
            @Override public void print(String line) { System.out.println(line); }
            @Override public String line(String question) { throw new Stop("対話できません"); }
            @Override public char[] password(String question) { throw new Stop("対話できません"); }
        };
    }

    /** 動いているjar。開発中に、jarにせずに動かしていれば null。 */
    static Path runningJar() {
        try {
            Path p = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(p) ? p : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** 中に入っているドライバ用プロセスのjarを取り出す。版が違えば名前も違うので、動いているものを壊さない。 */
    static Path workerJar(Home home) throws IOException {
        try (InputStream in = Main.class.getResourceAsStream("/db-mcp-worker.jar")) {
            if (in == null) throw new IOException("db-mcp-worker.jar が入っていません");
            byte[] content = in.readAllBytes();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
            Path target = home.app().resolve("db-mcp-worker-" + sha.substring(0, 12) + ".jar");
            if (!Files.exists(target) || !Drivers.sha256(target).equals(sha)) {
                SecureFiles.createDirectory(home.app());
                SecureFiles.write(target, content);
            }
            return target;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
