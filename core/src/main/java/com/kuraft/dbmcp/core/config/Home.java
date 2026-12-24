package com.kuraft.dbmcp.core.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** ~/.db-mcp の中の場所。 */
public record Home(Path root) {
    /** 環境変数 DB_MCP_HOME は、試験などで別の場所を使うときのもの。 */
    public static Home standard() {
        String other = System.getenv("DB_MCP_HOME");
        return new Home(other == null || other.isBlank() ? Path.of(System.getProperty("user.home"), ".db-mcp") : Path.of(other).toAbsolutePath());
    }

    public Path app() { return root.resolve("app"); }
    public Path bin() { return root.resolve("bin"); }
    public Path drivers() { return root.resolve("drivers"); }
    public Path settings() { return root.resolve("config/settings.toml"); }
    public Path driverConfigs() { return root.resolve("config/drivers"); }
    public Path connectionConfigs() { return root.resolve("config/connections"); }
    public Path connectionConfig(String name) { return connectionConfigs().resolve(name + ".toml"); }
    public Path driverConfig(String name) { return driverConfigs().resolve(name + ".toml"); }
    public Path secrets() { return root.resolve("secrets"); }
    public Path vault() { return secrets().resolve("vault.json"); }
    public Path state() { return root.resolve("state"); }
    /** ドライバ用プロセスの一時ファイル。DBの中身が書かれることがあるので、ほかの人に見えない所に置く。 */
    public Path work() { return state().resolve("work"); }
    public Path pending() { return root.resolve("pending"); }
    public Path logs() { return root.resolve("logs"); }
    /** 変更のパラメータと、変更前の行。DBの中身なので、logs とは分けて短い間だけ残す。 */
    public Path changes() { return root.resolve("changes"); }

    public void create() throws IOException {
        for (Path p : List.of(root, app(), bin(), drivers(), root.resolve("config"), driverConfigs(), connectionConfigs(), secrets(), state(), pending(), logs(), changes()))
            SecureFiles.createDirectory(p);
    }

    /** 画面に出すときの短い書き方。 */
    public String display(Path p) {
        Path user = Path.of(System.getProperty("user.home"));
        return p.startsWith(user) ? "~/" + user.relativize(p).toString().replace('\\', '/') : p.toString();
    }

    public boolean exists() { return Files.isDirectory(root); }
}
